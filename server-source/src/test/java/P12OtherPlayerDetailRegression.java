// 【模块职责】回归验证 0xC7FE -> 0x2F5A 他人角色详情查询、0x4D1E 隐私开关、容器布局与降级边界。
// 【上游入口与下游输出】直接通过 P12WaveRouter.dispatch 驱动 0xC7FE 与 0x4D1E，用带类型读取器校验全部 28 字段。
// 【线程模型与不变量】每组测试独占临时 SQLite 库，结束前关闭批写引擎并清理 WAL/SHM 文件，确保 errors() == 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 0x2F5A 容器或隐私逻辑后运行本测试与 P12AllWavesRegression。

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12InventoryTransformService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class P12OtherPlayerDetailRegression {
  private static final int OP_DETAIL_C2S = P12InventoryTransformService.OP_OTHER_PLAYER_DETAIL;
  private static final int OP_DETAIL_S2C = 0x2F5A;
  private static final int OP_ALLOW_DISPLAY = P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO;
  private static int assertions;

  private P12OtherPlayerDetailRegression() {}

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("P12OtherPlayerDetailRegression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, int serial, String account) {
    Session session = new Session("detail-test-" + characterId, null, null);
    session.characterId(characterId);
    session.playerSerial(serial);
    session.account(account);
    return session;
  }

  private static Packet dispatchSingle(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "dispatch handled op=0x" + Integer.toHexString(opcode));
    check(emitted.size() == 1, "single reply emitted for op=0x" + Integer.toHexString(opcode));
    return emitted.get(0);
  }

  private static void dispatchStateful(Database db, Session session, int opcode, byte[] body) {
    List<Packet> emitted = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, session, new Packet(opcode, body), emitted::add);
    check(handled, "stateful dispatch handled op=0x" + Integer.toHexString(opcode));
    check(emitted.isEmpty(), "stateful op emits no reply");
  }

  private static byte[] allowDisplayBody(boolean allowed) {
    byte[] body = new byte[9];
    body[8] = (byte) (allowed ? 1 : 0);
    return body;
  }

  private static void seedFullDb(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT)");
      st.execute("INSERT INTO ClassInfo VALUES (1,'Warrior','1'),(2,'Rogue','2'),(3,'Mage','3')");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT,"
          + " class_id INTEGER, level INTEGER, delete_at TEXT, revive_stone_pccafe INTEGER DEFAULT 0)");
      st.execute("INSERT INTO game_character VALUES "
          + "(1001, 10, 'HeroA', 1, 45, NULL, 0),"
          + "(2002, 20, 'HeroB', 3, 72, NULL, 3),"
          + "(3003, 30, 'DeletedHero', 2, 50, '2026-01-01T00:00:00', 0)");
      st.execute("CREATE TABLE character_protocol_identity(character_id INTEGER PRIMARY KEY, player_serial INTEGER)");
      st.execute("INSERT INTO character_protocol_identity VALUES (1001, 1001), (2002, 2002)");
      st.execute("CREATE TABLE character_vip(character_id INTEGER PRIMARY KEY, vip_point INTEGER, vip_step INTEGER)");
      st.execute("INSERT INTO character_vip VALUES (2002, 4800, 5)");
      st.execute("CREATE TABLE character_protocol_customizing_state(character_id INTEGER PRIMARY KEY, skin_index INTEGER)");
      st.execute("INSERT INTO character_protocol_customizing_state VALUES (2002, 4)");
      st.execute("CREATE TABLE character_protocol_customizing(character_id INTEGER, part_type TEXT,"
          + " mesh_index INTEGER, color1_index INTEGER, color2_index INTEGER)");
      st.execute("INSERT INTO character_protocol_customizing VALUES "
          + "(2002,'HEAD',2,5,7),(2002,'UPPER',3,8,9),(2002,'EYE',1,4,0)");
      st.execute("CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, EquipInfo_PetInfoId TEXT,"
          + " EquipInfo_EquipmentSetInfoId TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      st.execute("INSERT INTO ItemInfo VALUES "
          + "(101,'Weapon_Mage_70','','','AttackPower','500'),"
          + "(102,'Avatar_Hat_01','','SET_A','MaxHp','200')");
      st.execute("CREATE TABLE EquipmentSetInfo(row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipParts TEXT)");
      st.execute("INSERT INTO EquipmentSetInfo VALUES (1,'SET_A','Item/EquipmentSetAvatarInfo_CN.xml','HEAD')");
      st.execute("CREATE TABLE EquipEffectInfo(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, MinEquipedCount INTEGER)");
      st.execute("INSERT INTO EquipEffectInfo VALUES (1,'EquipmentSetInfo','1',1)");
      st.execute("CREATE TABLE IncreaseStatus(row_id INTEGER PRIMARY KEY, _parent_table TEXT, _parent_row_id TEXT, Id TEXT, IncreaseType TEXT, Value REAL)");
      st.execute("INSERT INTO IncreaseStatus VALUES (1,'EquipEffectInfo','1','AttackPower','ADD',125.0)");
      st.execute("CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
          + " item_row_id INTEGER, item_id TEXT, grade TEXT, durability REAL, item_serial INTEGER,"
          + " item_serial_hi INTEGER, enhance_level INTEGER, equipped INTEGER)");
      st.execute("INSERT INTO character_inventory VALUES "
          + "(501, 2002, 101, 'Weapon_Mage_70', 'LEGEND', 100.0, 777, 0, 12, 1),"
          + "(502, 2002, 102, 'Avatar_Hat_01', 'RARE', 100.0, 778, 0, 0, 1)");
      st.execute("CREATE TABLE p3_worn(character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER)");
      st.execute("INSERT INTO p3_worn VALUES (2002, 1, 0, 502, 1), (2002, 1, 1, 501, 1)");
      st.execute("CREATE TABLE p3_dye(instance INTEGER, channel INTEGER, color INTEGER)");
      st.execute("INSERT INTO p3_dye VALUES (502, 0, 1)");
      st.execute("CREATE TABLE p4_avatar_visibility(character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER)");
      st.execute("INSERT INTO p4_avatar_visibility VALUES (2002, 1, 0, 1)");
      st.execute("CREATE TABLE p4_hidden_equipment(character_id INTEGER, selector INTEGER, hidden INTEGER)");
      st.execute("CREATE TABLE character_quest_equip_unlock(character_id INTEGER, equip_part TEXT)");
      st.execute("INSERT INTO character_quest_equip_unlock VALUES (2002,'EARRING'),(2002,'RING2')");
      st.execute("CREATE TABLE quest_equip_part_enum(name TEXT PRIMARY KEY, wire_value INTEGER)");
      st.execute("INSERT INTO quest_equip_part_enum VALUES ('EARRING', 12), ('RING2', 13)");
      st.execute("CREATE TABLE character_quest_title(character_id INTEGER, oid INTEGER, title_id TEXT)");
      st.execute("INSERT INTO character_quest_title VALUES (2002, 901, 'TITLE_HERO_01')");
      st.execute("CREATE TABLE p4_selected_title(character_id INTEGER, slot INTEGER, oid INTEGER)");
      st.execute("INSERT INTO p4_selected_title VALUES (2002, 0, 901)");
      st.execute("CREATE TABLE character_tolerance(character_id INTEGER, tolerance_type INTEGER, tolerance_value INTEGER)");
      st.execute("INSERT INTO character_tolerance VALUES (2002, 1, 350), (2002, 2, 420)");
      st.execute("CREATE TABLE character_quest_permanent_stat(character_id INTEGER, status_key TEXT, value INTEGER)");
      st.execute("INSERT INTO character_quest_permanent_stat VALUES (2002, 'OverPower', 888)");
      st.execute("CREATE TABLE p12_equipment_given_name(character_id INTEGER NOT NULL,"
          + " item_serial INTEGER NOT NULL, given_name TEXT NOT NULL, updated_at INTEGER NOT NULL,"
          + " PRIMARY KEY(character_id, item_serial))");
      st.execute("INSERT INTO p12_equipment_given_name VALUES (2002, 777, '星穹法杖', 1000)");
    }
  }

  private record DecodedDetail(
      int result, String playerId, int serial, String classType, long gameLevel,
      long tierAttackPower, float attackPowerForSecond, Map<Integer, Integer> tolerances,
      Map<String, Float> defaultStatus, Map<String, String> equipItems,
      Map<String, String> equipGivenNames, int equipColorCount,
      List<String> customParts, long skinColorIndex, Map<Integer, Map<Integer, Boolean>> avatarVis,
      boolean pcCafe, Map<Integer, List<Integer>> unlockedSlots, List<String> selectedTitles,
      float viability, String nameDisplayType, int nameDisplayColor, float totalAttackPower,
      float baseStatusRate, long vipPoint, int currentVipStep, boolean overcome, long overPower) {}

  private static DecodedDetail decodeTyped0x2F5A(byte[] body) {
    PacketReader r = new PacketReader(body);
    int result = (int) r.u32();
    String playerId = readWstr(r);
    check(r.u16() == 28515 && r.u16() == 40601, "OtherPlayerInfo struct_hdr");
    int serial = (int) r.u32();
    String classType = readWstr(r);
    long gameLevel = r.u32();
    long tierAtk = r.u32();
    float dps = Float.intBitsToFloat((int) r.u32());
    Map<Integer, Integer> tolerances = readIntMap(r, 30407);
    Map<String, Float> defaultStatus = readStringFloatMap(r, 26817);
    Map<String, String> equipItems = new LinkedHashMap<>();
    Map<String, String> equipGivenNames = new LinkedHashMap<>();
    int colorCount = readEquipInfoMap(r, 61345, equipItems, equipGivenNames);
    check(r.u16() == 41549 && r.u16() == 16305, "CustomizingData struct_hdr");
    List<String> customParts = readCustomParts(r, 11413);
    long skinIdx = r.u32();
    Map<Integer, Map<Integer, Boolean>> avatarVis = readAvatarVisMap(r, 12457);
    boolean pcCafe = r.u8() == 1;
    Map<Integer, List<Integer>> unlockedSlots = readUnlockedMap(r, 26732);
    List<String> selectedTitles = readWstrArray(r, 24536);
    readEmptyMap(r, 3004);
    readEmptyMap(r, 12009);
    readEmptyMap(r, 46682);
    float viability = Float.intBitsToFloat((int) r.u32());
    String nameType = readWstr(r);
    int nameColor = (int) r.u32();
    float totalAtk = Float.intBitsToFloat((int) r.u32());
    float baseRate = Float.intBitsToFloat((int) r.u32());
    long vipPoint = r.u32();
    int vipStep = (int) r.u32();
    boolean overcome = r.u8() == 1;
    long overPower = r.u32();
    check(r.remaining() == 0, "0 unread bytes in 0x2F5A, remaining=" + r.remaining());
    return new DecodedDetail(result, playerId, serial, classType, gameLevel, tierAtk, dps,
        tolerances, defaultStatus, equipItems, equipGivenNames, colorCount, customParts, skinIdx, avatarVis,
        pcCafe, unlockedSlots, selectedTitles, viability, nameType, nameColor, totalAtk,
        baseRate, vipPoint, vipStep, overcome, overPower);
  }

  private static String readWstr(PacketReader r) {
    int units = r.u16();
    byte[] raw = r.bytes(units * 2);
    check(raw[raw.length - 1] == 0 && raw[raw.length - 2] == 0, "NUL terminated wstr");
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static Map<Integer, Integer> readIntMap(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "int map hdr");
    long count = r.u32();
    Map<Integer, Integer> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      out.put((int) r.u32(), (int) r.u32());
    }
    return out;
  }

  private static Map<String, Float> readStringFloatMap(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "str-f32 map hdr");
    long count = r.u32();
    Map<String, Float> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      out.put(readWstr(r), Float.intBitsToFloat((int) r.u32()));
    }
    return out;
  }

  private static int readEquipInfoMap(
      PacketReader r, int tag, Map<String, String> out, Map<String, String> givenNamesOut) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "EquipInfo hdr");
    long count = r.u32();
    int totalColors = 0;
    int pairType = OpcodeHash.hash16("pair");
    int renderType = OpcodeHash.hash16("Apple::RenderItem");
    int colorTag = OpcodeHash.hash16("ChannelColors");
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.mapKeyTag16(i) && r.u16() == pairType, "EquipInfo key");
      int tab = r.u16();
      int slot = r.u16();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i) && r.u16() == renderType, "EquipInfo val");
      String itemId = readWstr(r);
      String givenName = "";
      if (!itemId.isEmpty()) {
        readWstr(r);
        r.u32();
        r.u32();
        r.u8();
        r.u8();
        readWstr(r);
        givenName = readWstr(r);
        check(r.u16() == colorTag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "ChannelColors hdr");
        long cCount = r.u32();
        totalColors += (int) cCount;
        for (int c = 0; c < cCount; c++) {
          r.bytes(16);
        }
        readWstr(r);
        r.u32();
      }
      out.put(tab + ":" + slot, itemId);
      givenNamesOut.put(tab + ":" + slot, givenName);
    }
    return totalColors;
  }

  private static List<String> readCustomParts(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "CustomizingPartDatas hdr");
    long count = r.u32();
    int type = OpcodeHash.hash16("Apple::CustomizingData::CustomizingPartData");
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      check(r.u16() == P12BinaryWireCodec.itemTag16(i) && r.u16() == type, "custom part item");
      out.add(readWstr(r));
      r.bytes(3);
    }
    return out;
  }

  private static Map<Integer, Map<Integer, Boolean>> readAvatarVisMap(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarVisibleInfo hdr");
    long count = r.u32();
    Map<Integer, Map<Integer, Boolean>> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int tab = (int) r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "AvatarVisibleInfo inner hdr");
      long inner = r.u32();
      Map<Integer, Boolean> slots = new LinkedHashMap<>();
      for (int j = 0; j < inner; j++) {
        slots.put((int) r.u32(), r.u8() == 1);
      }
      out.put(tab, slots);
    }
    return out;
  }

  private static Map<Integer, List<Integer>> readUnlockedMap(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "UnlockedEquipSlotList hdr");
    long count = r.u32();
    Map<Integer, List<Integer>> out = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int tab = (int) r.u32();
      check(r.u16() == P12BinaryWireCodec.mapValueTag16(i)
          && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "UnlockedEquipSlotList inner hdr");
      long inner = r.u32();
      List<Integer> slots = new ArrayList<>();
      for (int j = 0; j < inner; j++) {
        slots.add((int) r.u32());
      }
      out.put(tab, slots);
    }
    return out;
  }

  private static List<String> readWstrArray(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.ARRAY_TYPE_TAG, "wstr array hdr");
    long count = r.u32();
    List<String> out = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      out.add(readWstr(r));
    }
    return out;
  }

  private static void readEmptyMap(PacketReader r, int tag) {
    check(r.u16() == tag && r.u16() == P12BinaryWireCodec.MAP_TYPE_TAG, "empty map hdr");
    check(r.u32() == 0L, "empty map count == 0");
  }

  private static void verifyRealProfileAndPrivacy(Path dir) throws Exception {
    Path dbPath = dir.resolve("full.db");
    var schema = P12BinaryWireCodec.route(OP_DETAIL_C2S);
    try (Database db = new Database(dbPath.toString())) {
      try {
        seedFullDb(db);
        Session a = makeSession(1001, 99999, "AccA");
        Session b = makeSession(2002, 88888, "AccB");

        // 1. 真实角色查询（A 查 B）+ 重登后复读一致
        Packet p1 = dispatchSingle(db, a, OP_DETAIL_C2S, RoleListBuilder.wstr("HeroB"));
        check(p1.opcode() == OP_DETAIL_S2C, "S2C opcode is 0x2F5A");
        DecodedDetail d = decodeTyped0x2F5A(p1.body());
        check(d.result() == 0, "real detail Result == 0");
        check("HeroB".equals(d.playerId()), "PlayerId is HeroB");
        check(d.serial() == 2002 && d.serial() != 99999, "Serial is target 2002, not requester 99999");
        check("Mage".equals(d.classType()), "ClassType is Mage, not hardcoded Warrior");
        check(d.gameLevel() == 72L, "GameLevel is 72, not hardcoded 60");
        check(d.tierAttackPower() > 0L && d.tierAttackPower() != 15000L, "real TierAttackPower");
        check(d.totalAttackPower() > 0.0F && d.totalAttackPower() != 25000.0F, "real TotalAttackPower");
        check(d.vipPoint() == 4800L && d.currentVipStep() == 5, "real VIP point & step");
        check(d.overcome() && d.overPower() == 888L && d.pcCafe(), "Overcome/OverPower/PcCafe");
        check(d.skinColorIndex() == 4L, "SelectedSkinColorIndex == 4");
        check("Weapon_Mage_70".equals(d.equipItems().get("1:1")), "EquipInfo has worn weapon avatar");
        check("星穹法杖".equals(d.equipGivenNames().get("1:1")), "EquipInfo propagates non-empty GivenName");
        check("Avatar_Hat_01".equals(d.equipItems().get("1:0")), "EquipInfo has avatar hat");
        check("".equals(d.equipGivenNames().get("1:0")), "EquipInfo keeps empty GivenName for un-engraved item");
        check(d.equipColorCount() >= 1, "EquipInfo carries dyed ChannelColors");
        check(d.customParts().equals(List.of("HEAD", "UPPER", "EYE")), "CustomizingPartDatas matches");
        check(Boolean.TRUE.equals(d.avatarVis().get(1).get(0)), "AvatarVisibleInfo matches");
        check(List.of(12, 13).equals(d.unlockedSlots().get(0)), "UnlockedEquipSlotList matches");
        check(List.of("TITLE_HERO_01").equals(d.selectedTitles()), "SelectedTitles matches");
        check(d.defaultStatus().containsKey("AttackPower"), "DefaultStatusData non-empty");
        check(Integer.valueOf(350).equals(d.tolerances().get(1)), "Tolerances matches");

        Session aRelogin = makeSession(1001, 99999, "AccA");
        Packet p2 = dispatchSingle(db, aRelogin, OP_DETAIL_C2S, RoleListBuilder.wstr("HeroB"));
        check(Arrays.equals(p1.body(), p2.body()), "re-login detail payload is identical");

        // 2. 隐私开关拦截（0x4D1E 关闭 -> A 被拒且 12 容器全空 -> B 查自己放行 -> 重开恢复）
        dispatchStateful(db, b, OP_ALLOW_DISPLAY, allowDisplayBody(false));
        Session aAfterPrivacy = makeSession(1001, 99999, "AccA");
        Packet denied = dispatchSingle(db, aAfterPrivacy, OP_DETAIL_C2S, RoleListBuilder.wstr("HeroB"));
        Map<String, Object> deniedDecoded = P12BinaryWireCodec.decodeReply(schema, denied.body());
        check(((Number) deniedDecoded.get("Result")).intValue() == 1, "privacy deny Result == 1");
        check("HeroB".equals(deniedDecoded.get("PlayerId")), "privacy deny keeps target PlayerId");
        check(((Number) deniedDecoded.get("Serial")).intValue() == 0, "privacy deny zeros Serial");
        check("".equals(deniedDecoded.get("ClassType")), "privacy deny clears ClassType");
        check(((Number) deniedDecoded.get("GameLevel")).longValue() == 0L, "privacy deny zeros GameLevel");

        Session bSelf = makeSession(2002, 88888, "AccB");
        Packet selfOk = dispatchSingle(db, bSelf, OP_DETAIL_C2S, RoleListBuilder.wstr("HeroB"));
        DecodedDetail selfDetail = decodeTyped0x2F5A(selfOk.body());
        check(selfDetail.result() == 0 && selfDetail.serial() == 2002, "self query bypasses privacy");

        dispatchStateful(db, bSelf, OP_ALLOW_DISPLAY, allowDisplayBody(true));
        Packet restored = dispatchSingle(db, aAfterPrivacy, OP_DETAIL_C2S, RoleListBuilder.wstr("HeroB"));
        DecodedDetail restoredDetail = decodeTyped0x2F5A(restored.body());
        check(restoredDetail.result() == 0 && "Mage".equals(restoredDetail.classType()), "re-enabled detail");

        // 3. 空包体、畸形字节、不存在角色、软删除角色
        byte[][] badPayloads = {
          new byte[0],
          new byte[] {(byte) 0xFF},
          new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF},
          new byte[] {2, 0, 'A', 0, 'B', 0},
          RoleListBuilder.wstr("NoSuchHero"),
          RoleListBuilder.wstr("DeletedHero")
        };
        for (byte[] bad : badPayloads) {
          Packet rej = dispatchSingle(db, a, OP_DETAIL_C2S, bad);
          Map<String, Object> rejDec = P12BinaryWireCodec.decodeReply(schema, rej.body());
          check(((Number) rejDec.get("Result")).intValue() == 1, "rejected empty/bad/missing/deleted");
        }
        SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(db);
        check(engine != null && engine.errors() == 0L, "WAL engine 0 errors on full DB");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void verifyIsolatedAndPartialDbs(Path dir) throws Exception {
    var schema = P12BinaryWireCodec.route(OP_DETAIL_C2S);
    try (Database isolated = new Database(dir.resolve("isolated.db").toString())) {
      try {
        Session a = makeSession(1, 100, "IsoA");
        Packet p = dispatchSingle(isolated, a, OP_DETAIL_C2S, RoleListBuilder.wstr("Anyone"));
        Map<String, Object> dec = P12BinaryWireCodec.decodeReply(schema, p.body());
        check(((Number) dec.get("Result")).intValue() == 1, "isolated DB without game_character rejects");
      } finally {
        P12WaveRouter.shutdownBatchEngine(isolated);
      }
    }
    try (Database partial = new Database(dir.resolve("partial.db").toString())) {
      try {
        try (Connection conn = partial.open();
            Statement st = conn.createStatement()) {
          st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, name TEXT, class_id INTEGER, level INTEGER)");
          st.execute("INSERT INTO game_character VALUES (301, 'PartialHero', 2, 33)");
        }
        Session a = makeSession(1, 999, "PartA");
        Packet p = dispatchSingle(partial, a, OP_DETAIL_C2S, RoleListBuilder.wstr("PartialHero"));
        DecodedDetail d = decodeTyped0x2F5A(p.body());
        check(d.result() == 0 && d.serial() == 301 && d.gameLevel() == 33L, "partial DB degrades cleanly");
        check(d.equipItems().isEmpty() && d.selectedTitles().isEmpty() && d.unlockedSlots().isEmpty(),
            "partial DB optional containers stay empty");
        SqliteWriteBatchEngine engine = P12WaveRouter.batchEngineFor(partial);
        check(engine != null && engine.errors() == 0L, "WAL engine 0 errors on partial DB");
      } finally {
        P12WaveRouter.shutdownBatchEngine(partial);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-p12-other-detail-");
    try {
      verifyRealProfileAndPrivacy(dir);
      verifyIsolatedAndPartialDbs(dir);
      System.out.println("{\"p12OtherPlayerDetailAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }
}
