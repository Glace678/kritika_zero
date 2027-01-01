/* 【模块职责】端到端回归验证时装快捷栏扩容生效、登记持久化、重登复读、一键换装、失效清理与非法请求原子回滚。
 * 【上游入口与下游输出】在隔离临时 SQLite 库中通过 P12WaveRouter 驱动 0xFD93/0x0F06/0x2483/0x951F 与宠物路由，校验线协议与落库一致性。
 * 【线程模型与不变量】主线程顺序驱动并在收尾关闭 Database 与批引擎，确保断言失败即时抛错。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 P12TownConvenienceService 或 P12InventoryTransformService 后运行 java -ea AvatarQuickSlotTownConvenienceRegression。
 */

import io.netty.channel.embedded.EmbeddedChannel;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12TownConvenienceService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.NativeWireCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleCreatedProjection;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RolePlayerInfoNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class AvatarQuickSlotTownConvenienceRegression {
  private static final int TAG_AVATAR_QUICKSLOTS = OpcodeHash.hash16("AvatarQuickSlots");
  private static final int TAG_REGIST_SERIAL_INFOS = OpcodeHash.hash16("RegistSerialInfos");
  private static int assertions;

  private AvatarQuickSlotTownConvenienceRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("AvatarQuickSlot regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String accountName) {
    Session session = new Session("avatar-qs-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(accountName);
    return session;
  }

  private static Packet dispatchPacket(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "route handled for 0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single reply emitted for 0x" + Integer.toHexString(opcode));
    return emitted.get(0);
  }

  private static byte[] encodeListReq(int pageIndex, int countPerPage) {
    return new PacketWriter().u32(pageIndex).u32(countPerPage).toByteArray();
  }

  private static byte[] encodeRegistReq(int slotIndex, Map<Integer, Long> partSerials) {
    PacketWriter writer =
        new PacketWriter()
            .u32(slotIndex)
            .u16(TAG_REGIST_SERIAL_INFOS)
            .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
            .u32(partSerials.size());
    for (Map.Entry<Integer, Long> entry : partSerials.entrySet()) {
      writer.u32(entry.getKey()).u64(entry.getValue());
    }
    return writer.toByteArray();
  }

  private static byte[] encodeEquipReq(int slotIndex) {
    return new PacketWriter().u32(slotIndex).toByteArray();
  }

  private record DecodedListReply(
      int result,
      long pageIndex,
      long countPerPage,
      long capacity,
      Map<Integer, Map<Integer, Long>> slots) {}

  private static DecodedListReply decodeListReply(Packet packet) {
    check(packet.opcode() == 0x0FBB, "0x0F06 replies with 0x0FBB");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    long pageIndex = reader.u32();
    long countPerPage = reader.u32();
    long capacity = reader.u32();
    check(reader.u16() == TAG_AVATAR_QUICKSLOTS, "AvatarQuickSlots tag16 matches");
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarQuickSlots outer map tag matches");
    int outerCount = (int) reader.u32();
    Map<Integer, Map<Integer, Long>> slots = new TreeMap<>();
    for (int i = 0; i < outerCount; i++) {
      int slotIdx = (int) reader.u32();
      check(reader.u16() == P12BinaryWireCodec.mapValueTag16(i), "outer value item_second_" + i);
      check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "inner map type tag matches");
      int innerCount = (int) reader.u32();
      Map<Integer, Long> inner = new TreeMap<>();
      for (int j = 0; j < innerCount; j++) {
        int partSlot = (int) reader.u32();
        long serial = reader.u64();
        inner.put(partSlot, serial);
      }
      slots.put(slotIdx, inner);
    }
    check(reader.remaining() == 0, "0x0FBB has zero trailing unread bytes");
    return new DecodedListReply(result, pageIndex, countPerPage, capacity, slots);
  }

  private record DecodedRegistReply(int result, long index, Map<Integer, Long> serials) {}

  private static DecodedRegistReply decodeRegistReply(Packet packet) {
    check(packet.opcode() == 0x9031, "0x2483 replies with 0x9031");
    PacketReader reader = new PacketReader(packet.body());
    int result = (int) reader.u32();
    long index = reader.u32();
    check(reader.u16() == TAG_REGIST_SERIAL_INFOS, "RegistSerialInfos tag16 matches");
    check(reader.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "RegistSerialInfos map tag matches");
    int count = (int) reader.u32();
    Map<Integer, Long> map = new TreeMap<>();
    for (int i = 0; i < count; i++) {
      int partSlot = (int) reader.u32();
      long serial = reader.u64();
      map.put(partSlot, serial);
    }
    check(reader.remaining() == 0, "0x9031 has zero trailing unread bytes");
    return new DecodedRegistReply(result, index, map);
  }

  private static int decodeEquipResult(Packet packet) {
    check(packet.opcode() == 0x1E1F, "0x951F replies with 0x1E1F");
    Map<String, Object> decoded =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT),
            packet.body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static List<String> dumpTable(Database db, String sql) throws Exception {
    List<String> rows = new ArrayList<>();
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      int cols = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= cols; i++) {
          if (i > 1) {
            sb.append('|');
          }
          sb.append(rs.getObject(i));
        }
        rows.add(sb.toString());
      }
    }
    return rows;
  }

  private static void seedTestSchema(Database db) throws Exception {
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS account ("
            + "id INTEGER PRIMARY KEY, login TEXT NOT NULL, cash_point INTEGER NOT NULL DEFAULT 0,"
            + " banned INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS game_character ("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, name TEXT NOT NULL,"
            + " level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1,"
            + " gold INTEGER NOT NULL DEFAULT 100000, dia INTEGER NOT NULL DEFAULT 0,"
            + " delete_at TEXT, updated_at TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_product ("
            + "product_id TEXT PRIMARY KEY, oid_product INTEGER NOT NULL DEFAULT 0,"
            + " price_point INTEGER NOT NULL DEFAULT 100, discount_price INTEGER NOT NULL DEFAULT 0,"
            + " on_shelf INTEGER NOT NULL DEFAULT 1, is_cash_usable INTEGER NOT NULL DEFAULT 1,"
            + " is_gold_usable INTEGER NOT NULL DEFAULT 0, purchase_limit INTEGER NOT NULL DEFAULT 0,"
            + " account_max_quantity INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS cash_purchase_log ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER, character_id INTEGER,"
            + " product_id TEXT, price_point INTEGER, cash_point_after INTEGER, result TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL UNIQUE,"
            + " InventoryTab TEXT NOT NULL, EquipInfo_EquipPart TEXT NOT NULL,"
            + " EquipInfo_EquipCategory TEXT NOT NULL DEFAULT '',"
            + " EquipInfo_LimitLevel TEXT NOT NULL DEFAULT '',"
            + " StatusCondition_key TEXT NOT NULL DEFAULT '')");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ClassInfo ("
            + "ClassType INTEGER NOT NULL, EquipCategories TEXT NOT NULL)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map ("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
            + " name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
            + " slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0,"
            + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
            + " stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0,"
            + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS p3_worn ("
            + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
            + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
            + " PRIMARY KEY(character_id, tab, slot))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS equipment_slot_map ("
            + "tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
            + " enabled INTEGER NOT NULL DEFAULT 1, required_unlock TEXT DEFAULT '',"
            + " PRIMARY KEY(tab_index, slot_index))");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock ("
            + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL,"
            + " PRIMARY KEY(character_id, equip_part))");

    exec(
        db,
        "INSERT OR REPLACE INTO inventory_tab_map VALUES"
            + "(0,'ROLE','EQUIPMENT_TAB','Equip','test'),"
            + "(4,'AVATAR','AVATAR_TAB','Avatar','test')");
    exec(
        db,
        "INSERT OR REPLACE INTO account(id,login,cash_point,banned) VALUES"
            + "(1,'AliceAcc',1000,0),(2,'PoorAcc',50,0)");
    exec(
        db,
        "INSERT OR REPLACE INTO game_character(id,account_id,name,level,class_id,gold,dia,delete_at,updated_at) VALUES"
            + "(101,1,'Alice',60,1,100000,0,NULL,'now'),(102,2,'Bob',60,1,100000,0,NULL,'now')");
    exec(
        db,
        "INSERT OR REPLACE INTO cash_product"
            + "(product_id,oid_product,price_point,discount_price,on_shelf,is_cash_usable,is_gold_usable,purchase_limit,account_max_quantity) "
            + "VALUES('entitlement_fd93',2001,200,0,1,1,0,0,0)");
    exec(
        db,
        "INSERT OR REPLACE INTO ClassInfo(ClassType,EquipCategories) VALUES"
            + "(1,'AVATAR_CLASS_1|AVATAR_ALL')");
    exec(
        db,
        "INSERT OR REPLACE INTO ItemInfo"
            + "(row_id,Id,InventoryTab,EquipInfo_EquipPart,EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key) VALUES"
            + "(1,'AVATAR_FACE_A','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)',''),"
            + "(2,'AVATAR_HEAD_A','AVATAR_TAB','HEAD','AVATAR_CLASS_1','(1,70)',''),"
            + "(3,'AVATAR_FACE_OLD','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)',''),"
            + "(4,'SWORD_BASIC','EQUIPMENT_TAB','WEAPON','WEAPON_CLASS_1','(1,70)',''),"
            + "(5,'AVATAR_BACK_LOCKED','AVATAR_TAB','BACK','AVATAR_CLASS_1','(1,70)',''),"
            + "(6,'AVATAR_FACE_WRONG_CLASS','AVATAR_TAB','FACE','AVATAR_CLASS_2','(1,70)',''),"
            + "(7,'AVATAR_FACE_MIN_LV_65','AVATAR_TAB','FACE','AVATAR_CLASS_1','(65,70)',''),"
            + "(8,'AVATAR_FACE_MAX_LV_50','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,50)',''),"
            + "(9,'AVATAR_FACE_STATUS_COND','AVATAR_TAB','FACE','AVATAR_CLASS_1','(1,70)','COND_VIP_ONLY'),"
            + "(10,'AVATAR_HEAD_WRONG_CLASS','AVATAR_TAB','HEAD','AVATAR_CLASS_2','(1,70)','')");
  }

  private static void insertInv(
      Database db,
      int characterId,
      int tab,
      int slotIndex,
      long serial,
      String itemId,
      int rowId,
      int equipped)
      throws Exception {
    long lo = serial & 0xFFFFFFFFL;
    long hi = serial >>> 32;
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "INSERT INTO character_inventory"
                    + "(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,item_row_id,stack_count,equipped,tab) "
                    + "VALUES(?,?,?,?,?,?,?,1,?,?)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, equipped == 1 ? 0 : SlotKey.of(slotIndex));
      ps.setInt(3, equipped == 1 ? -1 : slotIndex);
      ps.setLong(4, lo);
      ps.setLong(5, hi);
      ps.setString(6, itemId);
      ps.setInt(7, rowId);
      ps.setInt(8, equipped);
      ps.setInt(9, tab);
      ps.executeUpdate();
    }
  }

  private static void scenario1CashShopExpansion(Database db, Session alice, Session bob)
      throws Exception {
    // Initial capacity == 8, empty AvatarQuickSlots
    DecodedListReply init =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(init.result() == 0 && init.capacity() == 8L && init.slots().isEmpty(),
        "initial capacity is 8 with empty quickslots");

    long cashStart = queryLong(db, "SELECT cash_point FROM account WHERE id=1");
    // 1st expansion: 0xFD93 -> capacity becomes 16, cash deducted by 200
    Packet exp1 =
        dispatchPacket(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> exp1Dec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), exp1.body());
    check(((Number) exp1Dec.get("Result")).intValue() == 0, "1st 0xFD93 expansion succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashStart - 200L,
        "1st expansion deducted 200 cash");
    DecodedListReply after1 =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(after1.capacity() == 16L, "1st expansion raises capacity from 8 to 16");

    // 2nd expansion: capacity becomes 24
    Packet exp2 =
        dispatchPacket(db, alice, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> exp2Dec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), exp2.body());
    check(((Number) exp2Dec.get("Result")).intValue() == 0, "2nd 0xFD93 expansion succeeds");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=1") == cashStart - 400L,
        "2nd expansion deducted another 200 cash");
    DecodedListReply after2 =
        decodeListReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(after2.capacity() == 24L, "2nd expansion raises capacity to 24");

    // Insufficient cash for Bob (50 < 200): rejected and capacity remains 8
    Packet bobExp =
        dispatchPacket(db, bob, P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS, new byte[0]);
    Map<String, Object> bobExpDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12EconomyService.OP_CASHSHOP_EXPAND_AVATAR_QS), bobExp.body());
    check(((Number) bobExpDec.get("Result")).intValue() != 0,
        "insufficient cash expansion rejected for Bob");
    check(queryLong(db, "SELECT cash_point FROM account WHERE id=2") == 50L,
        "Bob cash unchanged after rejected expansion");
    DecodedListReply bobList =
        decodeListReply(
            dispatchPacket(
                db, bob, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, new byte[0]));
    check(bobList.capacity() == 8L, "Bob capacity remains 8");
  }

  private static void scenario2RegistPersistAndRelogin(Database db, Session alice) throws Exception {
    long serialFace = (1L << 32) | 1001L;
    long serialHead = (1L << 32) | 1002L;
    long serialOldFace = (1L << 32) | 1003L;
    insertInv(db, 101, 4, 0, serialFace, "AVATAR_FACE_A", 1, 0);
    insertInv(db, 101, 4, 1, serialHead, "AVATAR_HEAD_A", 2, 0);
    insertInv(db, 101, 4, -1, serialOldFace, "AVATAR_FACE_OLD", 3, 1);
    long oldFaceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_OLD'");
    exec(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(101,2,0," + oldFaceInst + ",1)");

    Map<Integer, Long> submitted = new LinkedHashMap<>();
    submitted.put(0, serialFace);
    submitted.put(1, serialHead);
    DecodedRegistReply regReply =
        decodeRegistReply(
            dispatchPacket(
                db,
                alice,
                P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(8, submitted)));
    check(regReply.result() == 0 && regReply.index() == 8L, "register slot 8 succeeds");
    check(regReply.serials().equals(submitted), "0x9031 RegistSerialInfos matches submitted map");

    // Simulate relogin: brand new Session + brand new P12WaveStateDao
    Session reloginAlice = makeSession(101, 10001, "AliceAcc");
    P12WaveStateDao freshDao = new P12WaveStateDao(db);
    check(freshDao.loadProgressionLevel(101, "avatar_quickslot_last", -1) == -1,
        "placeholder key avatar_quickslot_last is no longer written");

    // Page 0 (slots 0..7) should be empty; Page 1 (slots 8..15) should contain slot 8
    DecodedListReply page0 =
        decodeListReply(
            dispatchPacket(
                db, reloginAlice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, encodeListReq(0, 8)));
    check(page0.result() == 0 && page0.slots().isEmpty(), "page 0 does not contain slot 8");

    DecodedListReply page1 =
        decodeListReply(
            dispatchPacket(
                db, reloginAlice, P12InventoryTransformService.OP_AVATAR_QUICKSLOT_LIST, encodeListReq(1, 8)));
    check(page1.result() == 0 && page1.pageIndex() == 1L && page1.countPerPage() == 8L && page1.capacity() == 24L,
        "page 1 metadata matches");
    check(submitted.equals(page1.slots().get(8)),
        "relogin 0x0F06 nested map AvatarQuickSlots.get(8) matches persisted data");

    // Public read-only entry for login frames matches too
    Map<Integer, Map<Integer, Long>> directLoaded =
        P12TownConvenienceService.loadAvatarQuickSlots(db, 101L);
    check(submitted.equals(directLoaded.get(8)),
        "loadAvatarQuickSlots read-only API returns exact persisted map");
  }

  private static void scenario3EquipAndStaleCleanup(Database db, Session alice) throws Exception {
    long faceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_A'");
    long headInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_HEAD_A'");
    long oldFaceInst = queryLong(db, "SELECT id FROM character_inventory WHERE item_id='AVATAR_FACE_OLD'");

    int equipRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)));
    check(equipRes == 0, "0x951F equip slot 8 succeeds");
    check(queryLong(db, "SELECT instance FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=0") == faceInst,
        "AVATAR_FACE_A is now worn in p3_worn slot 0");
    check(queryLong(db, "SELECT instance FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=1") == headInst,
        "AVATAR_HEAD_A is now worn in p3_worn slot 1");
    check(queryLong(db, "SELECT equipped FROM character_inventory WHERE id=" + oldFaceInst) == 0L,
        "displaced AVATAR_FACE_OLD safely returned to bag");
    check(queryLong(db, "SELECT slot_index FROM character_inventory WHERE id=" + oldFaceInst) == 0L,
        "displaced AVATAR_FACE_OLD placed in vacated bag slot 0");

    // Delete AVATAR_HEAD_A (simulating sold/deleted item) and re-trigger 0x951F
    exec(db, "DELETE FROM p3_worn WHERE instance=" + headInst);
    exec(db, "DELETE FROM character_inventory WHERE id=" + headInst);
    int partialRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)));
    check(partialRes == 0, "0x951F with 1 missing item cleans stale entry and succeeds for valid item");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=8") == 1L,
        "stale part 1 automatically purged from p12_avatar_quickslot");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=8 AND part_slot=1") == 0L,
        "deleted item part_slot=1 removed");

    // Locked target slot rejected with rollback
    long serialBack = (1L << 32) | 1005L;
    insertInv(db, 101, 4, 2, serialBack, "AVATAR_BACK_LOCKED", 5, 0);
    exec(db, "INSERT OR REPLACE INTO equipment_slot_map(tab_index,slot_index,enabled,required_unlock) VALUES(2,5,1,'BACK_UNLOCK')");
    DecodedRegistReply regBack =
        decodeRegistReply(
            dispatchPacket(
                db,
                alice,
                P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(0, Map.of(5, serialBack))));
    check(regBack.result() == 0, "register locked part 5 to slot 0 succeeds");
    int lockedEquipRes =
        decodeEquipResult(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0)));
    check(lockedEquipRes != 0, "0x951F rejects equipping into locked avatar slot");
    check(queryLong(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=5") == 0L,
        "locked slot remains empty in p3_worn");
  }

  private static void scenario4InvalidRequestsAndAtomicRollback(
      Database db, Session alice, Session bob) throws Exception {
    long bobAvatarSerial = (2L << 32) | 2001L;
    long aliceSwordSerial = (1L << 32) | 2002L;
    long aliceFaceSerial = (1L << 32) | 1001L;
    insertInv(db, 102, 4, 0, bobAvatarSerial, "AVATAR_FACE_A", 1, 0);
    insertInv(db, 101, 0, 0, aliceSwordSerial, "SWORD_BASIC", 4, 0);

    List<String> qsBefore =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    List<String> invBefore =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");

    // 1) Empty packet on 0x2483
    DecodedRegistReply emptyReg =
        decodeRegistReply(
            dispatchPacket(db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, new byte[0]));
    check(emptyReg.result() != 0 && emptyReg.serials().isEmpty(), "empty 0x2483 rejected with empty map");

    // 2) Out-of-bounds slot (Bob has capacity 8, submits slot 8)
    DecodedRegistReply oobReg =
        decodeRegistReply(
            dispatchPacket(
                db, bob, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(8, Map.of(0, bobAvatarSerial))));
    check(oobReg.result() != 0 && oobReg.serials().isEmpty(), "out-of-bounds slot 8 rejected for Bob");

    // 3) Forged other character's serial (Alice submits Bob's serial)
    DecodedRegistReply otherOwnerReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(1, Map.of(0, bobAvatarSerial))));
    check(otherOwnerReg.result() != 0 && otherOwnerReg.serials().isEmpty(), "other player's serial rejected");

    // 4) Non-avatar item (Alice submits basic sword)
    DecodedRegistReply nonAvatarReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, encodeRegistReq(1, Map.of(0, aliceSwordSerial))));
    check(nonAvatarReg.result() != 0 && nonAvatarReg.serials().isEmpty(), "non-avatar item rejected");

    // 5) Trailing dirty bytes
    byte[] validBytes = encodeRegistReq(1, Map.of(0, aliceFaceSerial));
    byte[] dirtyBytes = new byte[validBytes.length + 1];
    System.arraycopy(validBytes, 0, dirtyBytes, 0, validBytes.length);
    dirtyBytes[dirtyBytes.length - 1] = 0x7F;
    DecodedRegistReply dirtyReg =
        decodeRegistReply(
            dispatchPacket(db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT, dirtyBytes));
    check(dirtyReg.result() != 0 && dirtyReg.serials().isEmpty(), "trailing dirty bytes rejected");

    List<String> qsAfter =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    List<String> invAfter =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");
    check(qsBefore.equals(qsAfter), "p12_avatar_quickslot row-for-row unchanged after invalid requests");
    check(invBefore.equals(invAfter), "character_inventory row-for-row unchanged after invalid requests");
  }

  private static void scenario5PetBranchesUntouched(Database db, Session alice) {
    Packet petPct =
        dispatchPacket(
            db, alice, P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT, new byte[0]);
    Map<String, Object> petPctDec =
        P12BinaryWireCodec.decodeReply(
            P12BinaryWireCodec.route(P12InventoryTransformService.OP_CHANGE_PET_STAT_PCT),
            petPct.body());
    check(((Number) petPctDec.get("Result")).intValue() == 1
            && ((Number) petPctDec.get("NewPercentage")).intValue() == 0,
        "adjacent pet stat pct branch routes to P12PetTransformBridge unaffected");
  }

  private static void scenario6WearQualificationAndOnlineTownAliveGuards(
      Database db, Session alice) throws Exception {
    long serialWrongClassFace = (1L << 32) | 3001L;
    long serialMinLv65 = (1L << 32) | 3002L;
    long serialMaxLv50 = (1L << 32) | 3003L;
    long serialStatusCond = (1L << 32) | 3004L;
    long serialWrongClassHead = (1L << 32) | 3005L;
    long serialValidFace = (1L << 32) | 1001L;
    insertInv(db, 101, 4, 3, serialWrongClassFace, "AVATAR_FACE_WRONG_CLASS", 6, 0);
    insertInv(db, 101, 4, 4, serialMinLv65, "AVATAR_FACE_MIN_LV_65", 7, 0);
    insertInv(db, 101, 4, 5, serialMaxLv50, "AVATAR_FACE_MAX_LV_50", 8, 0);
    insertInv(db, 101, 4, 6, serialStatusCond, "AVATAR_FACE_STATUS_COND", 9, 0);
    insertInv(db, 101, 4, 7, serialWrongClassHead, "AVATAR_HEAD_WRONG_CLASS", 10, 0);

    List<String> qsBeforeReg =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");

    // 1) 0x2483 atomically rejects cross-class, under-min-level, over-max-level, and non-blank StatusCondition_key
    DecodedRegistReply wrongClassReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialWrongClassFace))));
    check(wrongClassReg.result() != 0 && wrongClassReg.serials().isEmpty(),
        "0x2483 rejects cross-class avatar");

    DecodedRegistReply underMinReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialMinLv65))));
    check(underMinReg.result() != 0 && underMinReg.serials().isEmpty(),
        "0x2483 rejects avatar above character level (below minLevel)");

    DecodedRegistReply overMaxReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialMaxLv50))));
    check(overMaxReg.result() != 0 && overMaxReg.serials().isEmpty(),
        "0x2483 rejects avatar below character level (above maxLevel)");

    DecodedRegistReply statusCondReg =
        decodeRegistReply(
            dispatchPacket(
                db, alice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                encodeRegistReq(2, Map.of(0, serialStatusCond))));
    check(statusCondReg.result() != 0 && statusCondReg.serials().isEmpty(),
        "0x2483 rejects avatar with non-blank StatusCondition_key");

    List<String> qsAfterReg =
        dumpTable(db, "SELECT character_id,slot_index,part_slot,item_serial FROM p12_avatar_quickslot ORDER BY 1,2,3");
    check(qsBeforeReg.equals(qsAfterReg),
        "p12_avatar_quickslot unchanged after qualification-rejected 0x2483");

    // 2) Pre-seeded legacy quickslots with unqualified entries rejected or filtered on 0x951F
    exec(db, "INSERT OR REPLACE INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,updated_at) "
        + "VALUES (101,2,0," + serialWrongClassFace + ",1),"
        + "(101,3,0," + serialMinLv65 + ",1),"
        + "(101,4,0," + serialStatusCond + ",1)");
    List<String> wornBeforeLegacy =
        dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3");
    List<String> invBeforeLegacy =
        dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(2))) != 0,
        "0x951F rejects legacy pre-seeded cross-class quickslot");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(3))) != 0,
        "0x951F rejects legacy pre-seeded over-level quickslot");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(4))) != 0,
        "0x951F rejects legacy pre-seeded StatusCondition_key quickslot");
    check(wornBeforeLegacy.equals(
            dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3")),
        "p3_worn unchanged after rejected legacy 0x951F");
    check(invBeforeLegacy.equals(
            dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1")),
        "character_inventory unchanged after rejected legacy 0x951F");

    // Mixed slot (valid face + cross-class head): equips valid part, purges invalid part
    exec(db, "INSERT OR REPLACE INTO p12_avatar_quickslot(character_id,slot_index,part_slot,item_serial,updated_at) "
        + "VALUES (101,5,0," + serialValidFace + ",1),(101,5,1," + serialWrongClassHead + ",1)");
    check(decodeEquipResult(dispatchPacket(db, alice, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT,
            encodeEquipReq(5))) == 0,
        "0x951F with mixed valid+unqualified parts equips valid part and filters unqualified part");
    check(queryLong(db, "SELECT COUNT(*) FROM p3_worn WHERE character_id=101 AND tab=2 AND slot=1") == 0L,
        "unqualified cross-class head was NOT written to p3_worn");
    check(queryLong(db, "SELECT COUNT(*) FROM p12_avatar_quickslot WHERE character_id=101 AND slot_index=5 AND part_slot=1") == 0L,
        "unqualified cross-class head purged from p12_avatar_quickslot");

    // 3) Online non-town, online dead, and null clientSession reject 0x951F with Result=1
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session onlineAlice = new Session("avatar-qs-online-101", channel, Stage.GAME);
      onlineAlice.characterId(101);
      onlineAlice.playerSerial(10001);
      onlineAlice.account("AliceAcc");

      List<String> wornBeforeGate =
          dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3");
      List<String> invBeforeGate =
          dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");

      onlineAlice.villageEntry(false);
      onlineAlice.combatPlayerHp(100.0);
      check(decodeEquipResult(dispatchPacket(db, onlineAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8))) == 1,
          "online non-town 0x951F rejected with Result=1");

      onlineAlice.villageEntry(true);
      onlineAlice.combatPlayerHp(0.0);
      check(decodeEquipResult(dispatchPacket(db, onlineAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8))) == 1,
          "online dead 0x951F rejected with Result=1");

      Map<String, Object> nullOverrides = new HashMap<>();
      P12InventoryTransformService.handle(
          new P12WaveStateDao(db), 101, null, "InventorySystem",
          new Packet(P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(8)),
          nullOverrides);
      check(((Number) nullOverrides.get("Result")).intValue() == 1,
          "null clientSession 0x951F rejected with Result=1");

      check(wornBeforeGate.equals(
              dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3")),
          "p3_worn unchanged after online gate-rejected 0x951F");
      check(invBeforeGate.equals(
              dumpTable(db, "SELECT id,character_id,tab,slot_index,equipped FROM character_inventory ORDER BY 1")),
          "character_inventory unchanged after online gate-rejected 0x951F");
    } finally {
      channel.finishAndReleaseAll();
    }

    // 4) Missing ClassInfo / qualification columns fail closed with Result=1 without uncaught SQLException
    Path missingDir = Files.createTempDirectory("jfzr-avatar-qs-missing-schema-");
    Database missingDb = new Database(missingDir.resolve("missing.db").toString());
    try {
      exec(missingDb, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT)");
      exec(missingDb, "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
      exec(missingDb, "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, "
          + "slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT, item_row_id INTEGER DEFAULT 0, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
          + "expire_time TEXT, tab INTEGER DEFAULT 4)");
      exec(missingDb, "CREATE TABLE p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER DEFAULT 1)");
      Session tempAlice = makeSession(101, 10001, "AliceAcc");
      DecodedRegistReply missingReg =
          decodeRegistReply(
              dispatchPacket(
                  missingDb, tempAlice, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
                  encodeRegistReq(0, Map.of(0, serialValidFace))));
      check(missingReg.result() == 1, "missing qualification schema fails closed on 0x2483");
      check(decodeEquipResult(dispatchPacket(missingDb, tempAlice,
              P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0))) == 1,
          "missing qualification schema fails closed on 0x951F");
    } finally {
      P12WaveRouter.shutdownBatchEngine(missingDb);
      missingDb.close();
    }
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(
            Path.of("../resource-minimal"),
            Path.of("resource-minimal"),
            Path.of("../Resource"),
            Path.of("Resource"))) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal/Common/Script/Formula");
  }

  private static GameContext createTestContext(Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(ServerConfig.load(), db);
  }

  private static List<Packet> tryHandleAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, int opcode, byte[] body) {
    boolean handled = P12WaveRouter.tryHandle(ctx, session, new Packet(opcode, body));
    check(handled, "tryHandle handled 0x" + Integer.toHexString(opcode));
    List<Packet> out = new ArrayList<>();
    for (ByteBuf buf = channel.readOutbound(); buf != null; buf = channel.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        byte[] payload = new byte[len - FrameCodec.HEADER_LEN];
        buf.readBytes(payload);
        out.add(new Packet(op, payload));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static boolean hasOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return true;
      }
    }
    return false;
  }

  private static Packet findOpcode(List<Packet> packets, int opcode) {
    for (Packet p : packets) {
      if (p.opcode() == opcode) {
        return p;
      }
    }
    return null;
  }

  private static Database openFullGameDb(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("solo.balance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    EquipmentMigration.apply(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      for (String colDef :
          List.of(
              "gender INTEGER DEFAULT 0",
              "revive_stone INTEGER DEFAULT 0",
              "revive_stone_daily INTEGER DEFAULT 0",
              "revive_stone_pccafe INTEGER DEFAULT 0",
              "daily_time TEXT DEFAULT ''")) {
        String colName = colDef.split(" ")[0];
        if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", colName)) {
          st.execute("ALTER TABLE game_character ADD COLUMN " + colDef);
        }
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue(character_id INTEGER PRIMARY KEY,"
              + " business_day TEXT NOT NULL, base_spent INTEGER NOT NULL DEFAULT 0,"
              + " membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule(id INTEGER PRIMARY KEY CHECK(id=1),"
              + " base_max INTEGER NOT NULL DEFAULT 70, source TEXT NOT NULL DEFAULT 'test')");
      st.execute("INSERT OR REPLACE INTO fatigue_rule VALUES(1, 70, 'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_fatigue_rule(vip_step TEXT NOT NULL, step_level INTEGER"
              + " NOT NULL, bonus INTEGER NOT NULL DEFAULT 0, source TEXT NOT NULL DEFAULT 'test',"
              + " PRIMARY KEY(vip_step, step_level))");
      st.execute(
          "INSERT OR REPLACE INTO vip_fatigue_rule VALUES"
              + "('NONE',0,0,'test'),('BRONZE',1,20,'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression("
              + "character_id INTEGER PRIMARY KEY, skill_points INTEGER DEFAULT 0)");
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_progress", "tutorial_end_at")) {
        st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT DEFAULT ''");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO guild_rule(key, value) VALUES"
              + "('novice_leave_level', '50'),"
              + "('novice_join_level', '1'),"
              + "('novice_id', 'novice_guild'),"
              + "('novice_name', 'Novice')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id"
              + " TEXT NOT NULL UNIQUE,promotion TEXT NOT NULL DEFAULT '',master_character_id"
              + " INTEGER,level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,novice"
              + " INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,notice_title TEXT"
              + " NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',notice_writer TEXT"
              + " NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,created_at TEXT NOT"
              + " NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_member(character_id INTEGER PRIMARY KEY,guild_id"
              + " INTEGER NOT NULL,grade TEXT NOT NULL,memo TEXT NOT NULL DEFAULT '',title TEXT"
              + " NOT NULL DEFAULT '',contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT"
              + " NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild(character_id INTEGER PRIMARY"
              + " KEY,state TEXT NOT NULL CHECK(state IN ('JOINED','LEAVED')),updated_at INTEGER"
              + " NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_application(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,memo TEXT NOT NULL DEFAULT '',created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_invitation(guild_id INTEGER NOT NULL,character_id"
              + " INTEGER NOT NULL,inviter_id INTEGER NOT NULL,created_at INTEGER NOT"
              + " NULL,PRIMARY KEY(guild_id,character_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT DEFAULT 'false',"
              + " OwnerClassType TEXT DEFAULT '', UsableClassTypeList TEXT DEFAULT '',"
              + " SkillDetailInfo_MinLevelToLearn INTEGER DEFAULT 99)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_slot_map("
              + "slot TEXT, equip_tab TEXT, tab_index INTEGER NOT NULL, slot_index INTEGER NOT NULL,"
              + " inventory_tab TEXT, enabled INTEGER NOT NULL DEFAULT 1,"
              + " required_unlock TEXT DEFAULT '', PRIMARY KEY(tab_index, slot_index))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS inventory_tab_map("
              + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL,"
              + " name_cn TEXT NOT NULL, evidence TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO inventory_tab_map VALUES"
              + "(0,'ROLE','EQUIPMENT_TAB','Equip','test'),"
              + "(4,'AVATAR','AVATAR_TAB','Avatar','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_worn("
              + "character_id INTEGER NOT NULL, tab INTEGER NOT NULL, slot INTEGER NOT NULL,"
              + " instance INTEGER NOT NULL UNIQUE, visible INTEGER NOT NULL DEFAULT 1,"
              + " PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_dye("
              + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL,"
              + " PRIMARY KEY(instance, channel))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY, revision INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_rule("
              + "id INTEGER PRIMARY KEY CHECK(id=1), fatigue INTEGER NOT NULL,"
              + " sp INTEGER NOT NULL, skill TEXT NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_level("
              + "level INTEGER PRIMARY KEY, threshold INTEGER NOT NULL UNIQUE)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p3_guild_skill("
              + "gid INTEGER NOT NULL, skill TEXT NOT NULL, level INTEGER NOT NULL,"
              + " expire_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(gid, skill))");
      for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
        String ref = op.equals("DELETE") ? "OLD" : "NEW";
        st.execute(
            "CREATE TRIGGER IF NOT EXISTS p3_rev_p3_worn_" + op
                + " AFTER " + op + " ON p3_worn BEGIN"
                + " INSERT INTO p3_status_revision VALUES(" + ref + ".character_id, 1)"
                + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData("
              + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "INSERT OR REPLACE INTO DefaultStatusData VALUES"
              + "(1,'AttackPower','Float',''),"
              + "(2,'CriticalRating','Float',''),"
              + "(3,'Strength','Float',''),"
              + "(4,'MaxHp','Float',''),"
              + "(5,'Defense','Float','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip("
              + "account_id INTEGER PRIMARY KEY, vip_point INTEGER DEFAULT 0, membership_expire TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule("
              + "level INTEGER PRIMARY KEY, min_point INTEGER, tier TEXT, sub INTEGER)");
      st.execute(
          "INSERT OR REPLACE INTO vip_level_rule VALUES(0,0,'NONE',0),(1,100,'BRONZE',1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status("
              + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
              + "character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER,"
              + " PRIMARY KEY(character_id, tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
              + "character_id INTEGER, selector INTEGER, hidden INTEGER,"
              + " PRIMARY KEY(character_id, selector))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER, tutorial_id TEXT, PRIMARY KEY(character_id, tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
              + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting("
              + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_setting VALUES"
              + "('percent',100.0),('primary_step',20.0),('primary_linear',0.0005),"
              + "('primary_step_bonus',0.03),('attack_factor',1.0),"
              + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
              + "('critical_Min',0.0),('critical_Max',6.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
              + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
      st.execute(
          "INSERT OR REPLACE INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Quest("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest("
              + "character_id INTEGER, quest_id TEXT, state TEXT, on_notice INTEGER DEFAULT 0,"
              + " notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_rule_definition("
              + "quest_id TEXT PRIMARY KEY, category TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_history("
              + "character_id INTEGER, quest_id TEXT, completed_at TEXT, submitted_at TEXT,"
              + " archived_at TEXT, completed_count INTEGER DEFAULT 1,"
              + " PRIMARY KEY(character_id, quest_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
              + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
              + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, skill_tab, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quick_slot_state("
              + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1,"
              + " manually_changed INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS role_protocol_inventory_group("
              + "tab_index INTEGER PRIMARY KEY, slot_count INTEGER NOT NULL DEFAULT 0)");
      for (int t = 0; t < 13; t++) {
        st.execute("INSERT OR REPLACE INTO role_protocol_inventory_group VALUES(" + t + ", 0)");
      }
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title("
              + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, title_id TEXT NOT NULL,"
              + " oid INTEGER NOT NULL, PRIMARY KEY(character_id, slot))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title("
              + "character_id INTEGER NOT NULL, oid INTEGER NOT NULL, title_id TEXT NOT NULL,"
              + " PRIMARY KEY(character_id, title_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition("
              + "title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
              + "character_id INTEGER, status_key TEXT, value REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,"
              + " ActionListId TEXT, StageDefaultActionId TEXT, VillageDefaultActionId TEXT,"
              + " DefaultCustomizing_SelectedSkinColorIndex INTEGER DEFAULT 0,"
              + " BaseStatusId TEXT DEFAULT '', DefaultQuest TEXT DEFAULT '',"
              + " EquipCategories TEXT DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO ClassInfo VALUES"
              + "(1,'WARRIOR','1','WarriorAction','Idle','VillageIdle',0,'','','AVATAR_CLASS_1|AVATAR_ALL')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ItemInfo("
              + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, EquipInfo_EquipPart TEXT,"
              + " ItemLevel TEXT DEFAULT '1', EquipInfo_MaxDurability REAL DEFAULT 100.0,"
              + " EquipInfo_Identified TEXT DEFAULT 'true', EquipInfo_Status_key TEXT,"
              + " EquipInfo_Status_value TEXT, EquipInfo_SpecificIdentifyTableId TEXT DEFAULT '',"
              + " Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1,"
              + " MaxPossessionLimit INTEGER DEFAULT 0, src_file TEXT DEFAULT '',"
              + " EquipInfo_BaseStatusId TEXT DEFAULT '',"
              + " EquipInfo_PetInfoId TEXT DEFAULT '',"
              + " EquipInfo_EquipmentSetInfoId TEXT DEFAULT '',"
              + " EquipInfo_EquipCategory TEXT DEFAULT '',"
              + " EquipInfo_LimitLevel TEXT DEFAULT '',"
              + " StatusCondition_key TEXT DEFAULT '')");
      st.execute(
          "INSERT OR REPLACE INTO ItemInfo(row_id,Id,InventoryTab,EquipInfo_EquipPart,"
              + "EquipInfo_Status_key,EquipInfo_Status_value,"
              + "EquipInfo_EquipCategory,EquipInfo_LimitLevel,StatusCondition_key) VALUES"
              + "(1,'AVATAR_FACE_A','AVATAR_TAB','FACE','AttackPower','50.0','AVATAR_CLASS_1','(1,70)',''),"
              + "(2,'AVATAR_HEAD_A','AVATAR_TAB','HEAD','AttackPower','120.0','AVATAR_CLASS_1','(1,70)',''),"
              + "(3,'AVATAR_BACK_LOCKED','AVATAR_TAB','BACK','AttackPower','80.0','AVATAR_CLASS_1','(1,70)','')");
      st.execute("INSERT OR REPLACE INTO account(id,login,password_hash) VALUES(10,'SyncAcc','')");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(201,10,0,'SyncHero',1,60,50000)");
      st.execute(
          "INSERT OR REPLACE INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
              + " VALUES(202,10,1,'EmptyHero',1,60,50000)");
      st.execute(
          "INSERT OR REPLACE INTO character_fatigue VALUES(201,'2026-01-01',0,0),(202,'2026-01-01',0,0)");
      st.execute("INSERT OR REPLACE INTO character_progression VALUES(201,0),(202,0)");
    }
    String resRoot = resolveResourceRoot().toString();
    org.jfzr.data.RoleProtocolMigration.apply(db, resRoot);
    return db;
  }

  private static Map<Integer, Map<Integer, Long>> wireListToQuickSlots(Object rawList) {
    Map<Integer, Map<Integer, Long>> out = new TreeMap<>();
    if (!(rawList instanceof List<?> outer)) {
      return out;
    }
    for (Object slotObj : outer) {
      @SuppressWarnings("unchecked")
      Map<String, Object> slotMap = (Map<String, Object>) slotObj;
      int slotIdx = ((Number) slotMap.get("Key")).intValue();
      Map<Integer, Long> inner = new TreeMap<>();
      for (Object partObj : (List<?>) slotMap.get("Value")) {
        @SuppressWarnings("unchecked")
        Map<String, Object> partMap = (Map<String, Object>) partObj;
        inner.put(
            ((Number) partMap.get("Key")).intValue(),
            ((Number) partMap.get("Value")).longValue());
      }
      out.put(slotIdx, inner);
    }
    return out;
  }

  private static void scenario6OnlineTownAliveGateAndWearSync(Path dir) throws Exception {
    String prevResourceRoot = System.getProperty("jfzr.resourceRoot");
    Path realRes = resolveResourceRoot();
    Path testRes = dir.resolve("test-res");
    Path formulaDir = testRes.resolve("Common/Script/Formula");
    Files.createDirectories(formulaDir);
    try (var stream = Files.list(realRes.resolve("Common/Script/Formula"))) {
      for (Path p : stream.toList()) {
        if (Files.isRegularFile(p)) {
          Files.copy(p, formulaDir.resolve(p.getFileName()),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
      }
    }
    Path dbResDir = testRes.resolve("Common/Database");
    Files.createDirectories(dbResDir.resolve("Item"));
    Files.writeString(
        dbResDir.resolve("Item/AvatarDyeColorInfo.xml"),
        "<Root><AvatarDyeColorInfo><ColorInfoList>"
            + "<item><key value=\"0\"/><value value=\"(1.0,1.0,1.0,1.0)\"/></item>"
            + "</ColorInfoList></AvatarDyeColorInfo></Root>");
    Files.writeString(
        dbResDir.resolve("GuildInfo.xml"),
        "<Root><GuildInfo>"
            + "<MaxLevel value=\"1\"/>"
            + "<ConnectionGainGuildXp value=\"1\"/>"
            + "<SpentFatigueGainGuildXp value=\"1\"/>"
            + "<SpGainPerLevelUp value=\"1\"/>"
            + "<XpTable><item value=\"0\"/></XpTable>"
            + "<Skills><item><Id value=\"GUILD_PASSIVE_0\"/></item></Skills>"
            + "</GuildInfo></Root>");
    System.setProperty("jfzr.resourceRoot", testRes.toString());
    Database db = openFullGameDb(dir.resolve("sync-wear.db"));
    try (GameContext ctx = createTestContext(db)) {
      long serialFace = (3L << 32) | 3001L;
      long serialHead = (3L << 32) | 3002L;
      long serialLocked = (3L << 32) | 3003L;
      insertInv(db, 201, 4, 0, serialFace, "AVATAR_FACE_A", 1, 0);
      insertInv(db, 201, 4, -1, serialHead, "AVATAR_HEAD_A", 2, 1);
      insertInv(db, 201, 4, 2, serialLocked, "AVATAR_BACK_LOCKED", 3, 0);
      long headInst =
          queryLong(db, "SELECT id FROM character_inventory WHERE character_id=201 AND item_id='AVATAR_HEAD_A'");
      // Place AVATAR_HEAD_A in attribute avatar slot (tab=1, slot=1) with tab=2 slot=1 empty
      exec(db, "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES(201,1,1," + headInst + ",1)");

      EmbeddedChannel ch = new EmbeddedChannel();
      Session hero = new Session("sync-hero", ch, Stage.GAME);
      hero.account("SyncAcc");
      hero.accountId(10L);
      hero.selectCharacter(ctx.characters().findById(201));
      hero.playerSerial(20101);
      hero.villageEntry(true);
      hero.combatPlayerHp(1000.0);
      ctx.sessions().add(hero);
      ctx.sessions().claimAccountOwnership(hero);

      // Register slot 0 -> FACE (in bag), slot 1 -> HEAD (currently in p3_worn tab=1)
      List<Packet> reg0 =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
              encodeRegistReq(0, Map.of(0, serialFace)));
      check(decodeRegistReply(findOpcode(reg0, 0x9031)).result() == 0, "register slot 0 in town succeeds");
      List<Packet> reg1 =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
              encodeRegistReq(1, Map.of(1, serialHead)));
      check(decodeRegistReply(findOpcode(reg1, 0x9031)).result() == 0, "register slot 1 (tab=1 attr avatar) succeeds");

      // PR1-A: Non-town online session rejected with zero DB changes & zero WearSync
      List<String> wornBeforeGate =
          dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3");
      List<String> invBeforeGate =
          dumpTable(db, "SELECT id,tab,slot_index,equipped FROM character_inventory ORDER BY 1");
      hero.villageEntry(false);
      List<Packet> nonTownOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0));
      check(decodeEquipResult(findOpcode(nonTownOut, 0x1E1F)) != 0, "non-town 0x951F rejected by gate");
      check(!hasOpcode(nonTownOut, 56648) && !hasOpcode(nonTownOut, 8730), "non-town 0x951F emits no WearSync");

      // Dead town online session rejected too
      hero.villageEntry(true);
      hero.combatPlayerHp(0.0);
      List<Packet> deadOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0));
      check(decodeEquipResult(findOpcode(deadOut, 0x1E1F)) != 0, "dead town 0x951F rejected by gate");
      check(!hasOpcode(deadOut, 56648) && !hasOpcode(deadOut, 8730), "dead town 0x951F emits no WearSync");
      check(
          wornBeforeGate.equals(
              dumpTable(db, "SELECT character_id,tab,slot,instance FROM p3_worn ORDER BY 1,2,3")),
          "p3_worn unchanged after gated 0x951F");
      check(
          invBeforeGate.equals(
              dumpTable(db, "SELECT id,tab,slot_index,equipped FROM character_inventory ORDER BY 1")),
          "character_inventory unchanged after gated 0x951F");

      // PR1-B: Valid alive town 0x951F equip from bag triggers 60812 + WearSync (56648/48117/16326) + 8730
      hero.combatPlayerHp(1000.0);
      List<Packet> equipBagOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0));
      check(decodeEquipResult(findOpcode(equipBagOut, 0x1E1F)) == 0, "alive town 0x951F succeeds");
      check(hasOpcode(equipBagOut, 60812), "valid 0x951F emits 60812 inventory sync");
      check(hasOpcode(equipBagOut, 56648), "valid 0x951F WearSync emits 56648");
      check(hasOpcode(equipBagOut, 48117), "valid 0x951F WearSync emits 48117");
      check(hasOpcode(equipBagOut, 16326), "valid 0x951F WearSync emits 16326");
      check(hasOpcode(equipBagOut, 8730), "valid 0x951F WearSync emits 0x221A (8730) status bundle");
      String revAfterBagEquip = hero.actorStatusPublishedRevision();
      check(revAfterBagEquip != null && !revAfterBagEquip.isEmpty(), "actorStatusPublishedRevision set after equip");

      // Idempotent re-equip of already-worn slot 0 emits no redundant 60812 or WearSync frames
      List<Packet> idempotentOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(0));
      check(decodeEquipResult(findOpcode(idempotentOut, 0x1E1F)) == 0, "idempotent 0x951F returns Result=0");
      check(!hasOpcode(idempotentOut, 60812)
              && !hasOpcode(idempotentOut, 56648)
              && !hasOpcode(idempotentOut, 48117)
              && !hasOpcode(idempotentOut, 16326)
              && !hasOpcode(idempotentOut, 8730),
          "idempotent 0x951F with no wear change emits zero 60812/WearSync frames");

      // PR1-C: Move attribute avatar from p3_worn tab=1 -> empty tab=2 (syncedSlots empty, wearChanged=true!)
      List<Packet> moveTabOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(1));
      check(decodeEquipResult(findOpcode(moveTabOut, 0x1E1F)) == 0, "tab=1->tab=2 0x951F succeeds");
      check(
          queryLong(db, "SELECT tab FROM p3_worn WHERE character_id=201 AND instance=" + headInst) == 2L,
          "AVATAR_HEAD_A moved from p3_worn tab=1 to tab=2");
      check(hasOpcode(moveTabOut, 56648) && hasOpcode(moveTabOut, 48117) && hasOpcode(moveTabOut, 16326),
          "tab=1->tab=2 triggers WearSync 56648/48117/16326 even when syncedSlots is empty");
      check(hasOpcode(moveTabOut, 8730), "tab=1->tab=2 triggers ActorEquipmentStatusSync 8730");
      String revAfterTabMove = hero.actorStatusPublishedRevision();
      check(revAfterTabMove != null && !revAfterTabMove.equals(revAfterBagEquip),
          "actorStatusPublishedRevision updated after moving attribute avatar tab=1->tab=2");

      // PR1-D: Empty slot & locked slot 0x951F failure emits NO WearSync
      List<Packet> emptySlotOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(3));
      check(decodeEquipResult(findOpcode(emptySlotOut, 0x1E1F)) != 0, "empty quickslot 0x951F rejected");
      check(!hasOpcode(emptySlotOut, 56648) && !hasOpcode(emptySlotOut, 48117)
              && !hasOpcode(emptySlotOut, 16326) && !hasOpcode(emptySlotOut, 8730),
          "empty quickslot failure emits zero WearSync frames");

      exec(db, "INSERT OR REPLACE INTO equipment_slot_map(tab_index,slot_index,enabled,required_unlock) VALUES(2,5,1,'BACK_UNLOCK')");
      tryHandleAndDrain(
          ctx, hero, ch, P12InventoryTransformService.OP_REGIST_AVATAR_QUICKSLOT,
          encodeRegistReq(2, Map.of(5, serialLocked)));
      List<Packet> lockedSlotOut =
          tryHandleAndDrain(
              ctx, hero, ch, P12InventoryTransformService.OP_EQUIP_AVATAR_QUICKSLOT, encodeEquipReq(2));
      check(decodeEquipResult(findOpcode(lockedSlotOut, 0x1E1F)) != 0, "locked slot 0x951F rejected");
      check(!hasOpcode(lockedSlotOut, 56648) && !hasOpcode(lockedSlotOut, 48117)
              && !hasOpcode(lockedSlotOut, 16326) && !hasOpcode(lockedSlotOut, 8730),
          "locked slot failure emits zero WearSync frames");
      check(P12StockSaveBridge.WEAR_SYNC_KEY.equals("__wear_sync"), "WEAR_SYNC_KEY constant matches contract");
      ch.finishAndReleaseAll();

      // PR2-A: Login full frame (1230) & 58553 & AvatarQuickSlotPremiumCount
      P12WaveStateDao stateDao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
      stateDao.incrementProgressionLevel(201, "avatar_quickslot_capacity", "EXPAND", 16);
      P12WaveRouter.flushBatchEngine(db);

      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      RoleBusinessFrames.Snapshot heroSnap =
          frames.snapshot("SyncAcc", ctx.characters().findById(201), true);
      check(
          Long.valueOf(16L).equals(heroSnap.dynamicInfo().get("AvatarQuickSlotPremiumCount")),
          "RoleSaveProjection populates AvatarQuickSlotPremiumCount=16");
      check(
          Long.valueOf(16L)
              .equals(RoleProtocolDefaults.dynamic(stateDao, 201).get("AvatarQuickSlotPremiumCount")),
          "RoleProtocolDefaults.dynamic(stateDao, 201) populates AvatarQuickSlotPremiumCount=16");
      check(
          Long.valueOf(0L).equals(RoleProtocolDefaults.dynamic().get("AvatarQuickSlotPremiumCount")),
          "RoleProtocolDefaults.dynamic() default remains 0L");

      Map<Integer, Map<Integer, Long>> dbQuickSlots =
          P12TownConvenienceService.loadAvatarQuickSlots(db, 201L);
      check(dbQuickSlots.size() == 3, "dbQuickSlots contains 3 registered slots");

      Packet pkt1230 = frames.created(heroSnap);
      NativeWireCodec.Decoded dec1230 = RolePlayerInfoNativeCodec.decode(pkt1230.body());
      @SuppressWarnings("unchecked")
      Map<String, Object> decPlayer = (Map<String, Object>) dec1230.values().get("Player");
      @SuppressWarnings("unchecked")
      Map<String, Object> decDynamic = (Map<String, Object>) decPlayer.get("DynamicInfo");
      check(
          Long.valueOf(16L).equals(decDynamic.get("AvatarQuickSlotPremiumCount")),
          "1230 login frame decodes AvatarQuickSlotPremiumCount=16");
      check(
          dbQuickSlots.equals(wireListToQuickSlots(decPlayer.get("AvatarQuickSlots"))),
          "1230 login frame AvatarQuickSlots matches p12_avatar_quickslot exactly");

      Packet pkt58553 = frames.byOpcode(heroSnap, 58553);
      NativeWireCodec.Decoded dec58553 = RolePartialNativeCodec.decode(58553, pkt58553.body());
      check(
          dbQuickSlots.equals(wireListToQuickSlots(dec58553.values().get("AvatarQuickSlots"))),
          "58553 partial frame AvatarQuickSlots matches p12_avatar_quickslot exactly");

      // Verify premium count clamps at MAX_CAPACITY - DEFAULT_CAPACITY = 32
      stateDao.incrementProgressionLevel(201, "avatar_quickslot_capacity", "EXPAND", 80);
      P12WaveRouter.flushBatchEngine(db);
      check(
          RoleProtocolDefaults.avatarQuickSlotPremiumCount(db, 201L) == 32L,
          "AvatarQuickSlotPremiumCount clamps at 32 (MAX_CAPACITY - DEFAULT_CAPACITY)");

      // PR2-B: Empty role byte-compatibility & minimal DB missing-table degradation
      RoleBusinessFrames.Snapshot emptySnap =
          frames.snapshot("SyncAcc", ctx.characters().findById(202), true);
      Packet empty58553 = frames.byOpcode(emptySnap, 58553);
      NativeWireCodec.Decoded decEmpty58553 = RolePartialNativeCodec.decode(58553, empty58553.body());
      check(wireListToQuickSlots(decEmpty58553.values().get("AvatarQuickSlots")).isEmpty(),
          "empty character 58553 decodes empty AvatarQuickSlots");
      byte[] expectedEmptyAvatarBytes =
          new PacketWriter()
              .u16(TAG_AVATAR_QUICKSLOTS)
              .u16(P12BinaryWireCodec.MAP_TYPE_TAG)
              .u32(0)
              .toByteArray();
      int foundOffset = -1;
      byte[] emptyBody = empty58553.body();
      for (int i = 0; i <= emptyBody.length - expectedEmptyAvatarBytes.length; i++) {
        if (Arrays.equals(
            emptyBody, i, i + expectedEmptyAvatarBytes.length,
            expectedEmptyAvatarBytes, 0, expectedEmptyAvatarBytes.length)) {
          foundOffset = i;
          break;
        }
      }
      check(foundOffset >= 0, "empty character 58553 preserves exact 8-byte empty AvatarQuickSlots wire header");

      Packet empty1230 = frames.created(emptySnap);
      NativeWireCodec.Decoded decEmpty1230 = RolePlayerInfoNativeCodec.decode(empty1230.body());
      @SuppressWarnings("unchecked")
      Map<String, Object> decEmptyPlayer = (Map<String, Object>) decEmpty1230.values().get("Player");
      @SuppressWarnings("unchecked")
      Map<String, Object> decEmptyDynamic = (Map<String, Object>) decEmptyPlayer.get("DynamicInfo");
      check(wireListToQuickSlots(decEmptyPlayer.get("AvatarQuickSlots")).isEmpty(),
          "empty character 1230 decodes empty AvatarQuickSlots");
      check(Long.valueOf(0L).equals(decEmptyDynamic.get("AvatarQuickSlotPremiumCount")),
          "empty character 1230 decodes AvatarQuickSlotPremiumCount=0");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      if (prevResourceRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevResourceRoot);
      }
    }

    // Minimal DB missing both p12_avatar_quickslot and p12_progression_state degrades cleanly
    Database minimalDb = new Database(dir.resolve("minimal-empty.db").toString());
    try {
      check(RoleCreatedProjection.avatarQuickSlots(minimalDb, 999L).isEmpty(),
          "missing p12_avatar_quickslot table degrades to empty list without SQLException");
      check(RoleProtocolDefaults.avatarQuickSlotPremiumCount(minimalDb, 999L) == 0L,
          "missing p12_progression_state table degrades to 0L without SQLException");
    } finally {
      minimalDb.close();
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-avatar-qs-reg-");
    Database db = new Database(dir.resolve("avatar-qs.db").toString());
    try {
      seedTestSchema(db);
      Session alice = makeSession(101, 10001, "AliceAcc");
      Session bob = makeSession(102, 10002, "PoorAcc");
      scenario1CashShopExpansion(db, alice, bob);
      scenario2RegistPersistAndRelogin(db, alice);
      scenario3EquipAndStaleCleanup(db, alice);
      scenario4InvalidRequestsAndAtomicRollback(db, alice, bob);
      scenario5PetBranchesUntouched(db, alice);
      scenario6WearQualificationAndOnlineTownAliveGuards(db, alice);

      scenario6OnlineTownAliveGateAndWearSync(dir);
      System.out.println("{\"avatarQuickSlotTownConvenienceAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
    }
  }
}
