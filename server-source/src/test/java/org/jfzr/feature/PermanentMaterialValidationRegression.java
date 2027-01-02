// 【模块职责】统一验证宝石打孔、升孔、星纹碎片、星纹升星与骰子洗练五条路径的材料永久性校验与旧表兼容。
// 【上游入口与下游输出】通过独立临时 SQLite 库与 XML 夹具驱动三链路服务，核验拒绝零写入、永久材料对照成功及无 expire_time 列兼容。
// 【线程模型与不变量】每个用例隔离临时目录并在 finally 关闭批量写引擎、恢复系统属性与清理夹具，不污染仓库状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改三链路材料查询或校验逻辑后运行本回归并用 java -ea 验证。

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.InventoryTabIndex;

public final class PermanentMaterialValidationRegression {
  private static final int EQUIP_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");
  private static final int CHAR_ID = 7001;
  private static final String TIMED_FUTURE = "2099-01-01T00:00:00Z";
  private static final String TIMED_EXPIRED = "2020-01-01T00:00:00Z";

  private static int assertions;

  private PermanentMaterialValidationRegression() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyJewelMakeAndUpgradePermanentMaterial(true);
      verifyJewelMakeAndUpgradePermanentMaterial(false);
      verifyStarEngravePieceAndLevelUpPermanentMaterial(true);
      verifyStarEngravePieceAndLevelUpPermanentMaterial(false);
      verifyReforgeDicePermanentMaterial(true);
      verifyReforgeDicePermanentMaterial(false);
      System.out.println("PASS PermanentMaterialValidationRegression assertions=" + assertions);
    } finally {
      JewelRuleCatalog.clearTestOverride();
      JewelRuleCatalog.clearCache();
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
    }
  }

  private static void verifyJewelMakeAndUpgradePermanentMaterial(boolean withExpireCol) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-perm-jewel-");
    Path xmlDir = writeJewelXmlFixture(dir);
    JewelRuleCatalog.setTestOverride(JewelRuleCatalog.loadFromDirectory(xmlDir));
    try (Database db = new Database(dir.resolve("jewel.db").toString())) {
      try {
        seedJewelTables(db, withExpireCol);
        Session hero = makeSession(CHAR_ID, "PermJewelHero");
        long equipRow = insertJewelItem(db, CHAR_ID, EQUIP_TAB, 0, "Weapon_Test_01", 1, null, withExpireCol);
        if (withExpireCol) {
          long timedDrill = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 0, "Mat_Drill_01", 5, TIMED_FUTURE, true);
          long timedPolish = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 3, "Mat_Polish_01", 3, TIMED_FUTURE, true);
          assertJewelTimedRejected(db, hero, timedDrill, timedPolish, equipRow);
        } else {
          long legacyDrill = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 1, "Mat_Drill_01", 1, null, false);
          long legacyPolish = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 4, "Mat_Polish_01", 1, null, false);
          assertJewelPermSuccess(db, hero, equipRow, 1, legacyDrill, 4, legacyPolish, "无expire_time旧表");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      JewelRuleCatalog.clearTestOverride();
      cleanupDir(dir);
    }
  }

  private static void assertJewelTimedRejected(
      Database db, Session hero, long timedDrill, long timedPolish, long equipRow) throws Exception {
    Map<String, Object> timedMake = dispatchReply(
        db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 0));
    check(intVal(timedMake, "Result") == 1, "打孔路径拒绝限时打孔钻");
    check(queryGold(db, CHAR_ID) == 20_000L && queryRowStack(db, timedDrill) == 5,
        "限时打孔钻被拒后金币与材料零消耗");
    check(countTableRows(db, "p12_item_jewel_sockets") == 0, "限时打孔被拒后 p12_item_jewel_sockets 零写入");

    long permDrill = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 1, "Mat_Drill_01", 1, null, true);
    long permPolish = insertJewelItem(db, CHAR_ID, MATERIAL_TAB, 4, "Mat_Polish_01", 1, "", true);
    Map<String, Object> permMake = dispatchReply(
        db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 1));
    check(intVal(permMake, "Result") == 0, "打孔路径永久打孔钻(NULL)成功");
    check(queryRowStack(db, permDrill) == 0 && queryRowStack(db, timedDrill) == 5,
        "打孔仅消耗永久材料且不触碰限时材料");

    long goldBeforeUpgrade = queryGold(db, CHAR_ID);
    JewelSocketService.ItemSocketState beforeUp =
        JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), CHAR_ID, equipRow).orElseThrow();
    Map<String, Object> timedUp = dispatchReply(
        db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 3));
    check(intVal(timedUp, "Result") == 1, "升孔路径拒绝限时升孔石");
    check(queryGold(db, CHAR_ID) == goldBeforeUpgrade && queryRowStack(db, timedPolish) == 3,
        "限时升孔石被拒后金币与材料零消耗");
    JewelSocketService.ItemSocketState afterTimedUp =
        JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), CHAR_ID, equipRow).orElseThrow();
    check("Shape_Circle_Lv1".equals(afterTimedUp.primarySocketShapeId())
            && afterTimedUp.updatedAt() == beforeUp.updatedAt(),
        "限时升孔被拒后 p12_item_jewel_sockets 无变更");

    Map<String, Object> permUp = dispatchReply(
        db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, 4));
    check(intVal(permUp, "Result") == 0, "升孔路径永久升孔石(空串)成功");
    check(queryRowStack(db, permPolish) == 0 && queryRowStack(db, timedPolish) == 3,
        "升孔仅消耗永久材料且不触碰限时材料");
    JewelSocketService.ItemSocketState afterPermUp =
        JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), CHAR_ID, equipRow).orElseThrow();
    check("Shape_Circle_Lv2".equals(afterPermUp.primarySocketShapeId()),
        "永久升孔后主孔形态持久化为 Shape_Circle_Lv2");
  }

  private static void assertJewelPermSuccess(
      Database db, Session hero, long equipRow, int drillSlot, long drillRow,
      int polishSlot, long polishRow, String tag) throws Exception {
    Map<String, Object> makeRes = dispatchReply(
        db, hero, P12InventoryTransformService.OP_MAKE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, drillSlot));
    check(intVal(makeRes, "Result") == 0 && queryRowStack(db, drillRow) == 0, tag + " 打孔成功");
    Map<String, Object> upRes = dispatchReply(
        db, hero, P12InventoryTransformService.OP_UPGRADE_JEWEL_SOCKET,
        JewelSocketService.encodeSocketRequest(EQUIP_TAB, 0, 0, MATERIAL_TAB, polishSlot));
    check(intVal(upRes, "Result") == 0 && queryRowStack(db, polishRow) == 0, tag + " 升孔成功");
    JewelSocketService.ItemSocketState state =
        JewelSocketService.loadItemSocketState(new P12WaveStateDao(db), CHAR_ID, equipRow).orElseThrow();
    check("Shape_Circle_Lv2".equals(state.primarySocketShapeId()), tag + " 升孔状态已持久化");
  }

  private static void verifyStarEngravePieceAndLevelUpPermanentMaterial(boolean withExpireCol) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-perm-star-");
    StarEngraveRuleCatalog.setTestOverride(sampleStarRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dir.resolve("star.db").toString())) {
      try {
        seedStarTables(db, withExpireCol);
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session hero = makeSession(CHAR_ID, "PermStarHero");
        if (withExpireCol) {
          assertStarTimedRejectedThenPermSuccess(db, dao, hero);
        } else {
          assertStarLegacySuccess(db, dao, hero);
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      cleanupDir(dir);
    }
  }

  private static void assertStarTimedRejectedThenPermSuccess(
      Database db, P12WaveStateDao dao, Session hero) throws Exception {
    Map<String, Object> timedPiece = invokeStarPiece(dao, hero, 50001L, 0);
    check(Integer.valueOf(1).equals(timedPiece.get("Result")), "星纹碎片路径拒绝限时与过期材料");
    check(queryGold(db, CHAR_ID) == 20_000L && queryRowStack(db, 60001L) == 5 && queryRowStack(db, 60002L) == 5,
        "限时星纹碎片被拒后金币与材料零消耗");
    check(countTableRows(db, "p12_item_star_engrave") == 0
            && countTableRows(db, "p12_item_star_engrave_pieces") == 0,
        "限时星纹碎片被拒后 p12_item_star_engrave* 零写入");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
          + "(60011, 7001, 2, 10, 'MAT_STAR_PIECE', 2, 0, NULL),"
          + "(60012, 7001, 2, 11, 'MAT_STAR_PIECE', 2, 0, '  ')");
    }
    check(Integer.valueOf(0).equals(invokeStarPiece(dao, hero, 50001L, 0).get("Result")), "永久星纹碎片 slot 0 成功");
    check(Integer.valueOf(0).equals(invokeStarPiece(dao, hero, 50001L, 1).get("Result")), "永久星纹碎片 slot 1 成功");
    check(queryRowStack(db, 60001L) == 5 && queryRowStack(db, 60002L) == 5,
        "永久星纹碎片成功后过期与限时堆叠未消耗");
    check(queryRowStack(db, 60011L) == 0 && queryRowStack(db, 60012L) == 0, "永久星纹碎片堆叠(NULL/空串)已耗尽");

    long goldBeforeUp = queryGold(db, CHAR_ID);
    Map<String, Object> timedUp = invokeStarLevelUp(dao, hero, 50001L);
    check(Integer.valueOf(1).equals(timedUp.get("Result")), "星纹升星路径拒绝限时与过期材料");
    check(queryGold(db, CHAR_ID) == goldBeforeUp && queryRowStack(db, 60003L) == 5 && queryRowStack(db, 60004L) == 5,
        "限时星纹升星被拒后金币与材料零消耗");
    check(StarEngraveService.loadStarEngraveData(dao, CHAR_ID, 50001L).level() == 0,
        "限时星纹升星被拒后 star_level 保持为 0");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
          + "(60013, 7001, 2, 12, 'MAT_STAR_UP', 3, 0, '')");
    }
    check(Integer.valueOf(0).equals(invokeStarLevelUp(dao, hero, 50001L).get("Result")), "永久星纹升星成功");
    check(queryRowStack(db, 60003L) == 5 && queryRowStack(db, 60004L) == 5 && queryRowStack(db, 60013L) == 0,
        "星纹升星仅消耗永久材料且不触碰限时与过期材料");
    check(StarEngraveService.loadStarEngraveData(dao, CHAR_ID, 50001L).level() == 1, "永久星纹升星后 level=1");
  }

  private static void assertStarLegacySuccess(
      Database db, P12WaveStateDao dao, Session hero) throws Exception {
    check(Integer.valueOf(0).equals(invokeStarPiece(dao, hero, 50001L, 0).get("Result")), "无expire_time旧表碎片0成功");
    check(Integer.valueOf(0).equals(invokeStarPiece(dao, hero, 50001L, 1).get("Result")), "无expire_time旧表碎片1成功");
    check(Integer.valueOf(0).equals(invokeStarLevelUp(dao, hero, 50001L).get("Result")), "无expire_time旧表升星成功");
    check(StarEngraveService.loadStarEngraveData(dao, CHAR_ID, 50001L).level() == 1, "旧表升星后 level=1");
  }

  private static void verifyReforgeDicePermanentMaterial(boolean withExpireCol) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-perm-dice-");
    Path resDir = dir.resolve("Resource");
    writeDiceXmlFixture(resDir);
    String prevProp = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resDir.toString());
    try (Database db = new Database(dir.resolve("dice.db").toString())) {
      try {
        seedDiceTables(db, withExpireCol);
        Session hero = makeSession(CHAR_ID, "PermDiceHero");
        if (withExpireCol) {
          assertDiceTimedRejectedThenPermSuccess(db, hero);
        } else {
          Map<String, Object> legacyRes = sendDiceReforge(db, hero, 1001L);
          check(intVal(legacyRes, "Result") == 0, "无expire_time旧表骰子洗练成功");
          check(countTableRows(db, "p12_dice_reforge_state") == 2, "旧表骰子洗练写入 2 条词条状态");
        }
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      if (prevProp == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevProp);
      }
      cleanupDir(dir);
    }
  }

  private static void assertDiceTimedRejectedThenPermSuccess(Database db, Session hero) throws Exception {
    Map<String, Object> timedRes = sendDiceReforge(db, hero, 1001L);
    check(intVal(timedRes, "Result") != 0, "骰子洗练路径拒绝限时与过期洗练石");
    check(queryGold(db, CHAR_ID) == 20_000L && queryRowStack(db, 2001L) == 5 && queryRowStack(db, 2002L) == 5,
        "限时洗练石被拒后金币与材料零消耗");
    check(countTableRows(db, "p12_dice_reforge_state") == 0, "限时洗练石被拒后 p12_dice_reforge_state 零写入");

    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO character_inventory(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
          + "(2003, 7001, 1, 2, 'Mat_Dice_Stone', 1, 0, NULL),"
          + "(2004, 7001, 1, 3, 'Mat_Dice_Stone', 3, 0, '')");
    }
    Map<String, Object> permRes = sendDiceReforge(db, hero, 1001L);
    check(intVal(permRes, "Result") == 0, "永久洗练石(NULL+空串)对照洗练成功");
    check(queryRowStack(db, 2001L) == 5 && queryRowStack(db, 2002L) == 5,
        "骰子洗练成功后过期与限时洗练石均未消耗");
    check(queryRowStack(db, 2003L) == 0 && queryRowStack(db, 2004L) == 1,
        "骰子洗练仅消耗永久洗练石 3 个");
    check(countTableRows(db, "p12_dice_reforge_state") == 2, "永久洗练石洗练后写入 p12_dice_reforge_state");
  }

  private static Map<String, Object> invokeStarPiece(
      P12WaveStateDao dao, Session hero, long itemRowId, int pieceSlot) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    StarEngraveService.makePiece(
        dao, CHAR_ID, hero,
        new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
            StarEngraveService.encodeMakePieceRequest(itemRowId, pieceSlot)),
        overrides);
    return overrides;
  }

  private static Map<String, Object> invokeStarLevelUp(P12WaveStateDao dao, Session hero, long itemRowId) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    StarEngraveService.levelUp(
        dao, CHAR_ID, hero,
        new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
            StarEngraveService.encodeLevelUpRequest(itemRowId)),
        overrides);
    return overrides;
  }

  private static Map<String, Object> sendDiceReforge(Database db, Session hero, long instanceId) {
    byte[] body = new PacketWriter().u32(0).u32(0).u64(instanceId).toByteArray();
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(
        db, hero, new Packet(P12InventoryTransformService.OP_REFORGE_DICE_WIRE, body), replies::add);
    check(handled && replies.size() == 1, "骰子洗练路由返回 1 个回包");
    return P12BinaryWireCodec.decodeReply(0x6768, replies.get(0).body());
  }

  private static Map<String, Object> dispatchReply(Database db, Session hero, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    boolean handled = P12WaveRouter.dispatch(db, hero, new Packet(opcode, body), replies::add);
    check(handled && replies.size() == 1, "路由 0x" + Integer.toHexString(opcode) + " 返回 1 个回包");
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), replies.get(0).body());
  }

  private static void seedJewelTables(Database db, boolean withExpireCol) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL, "
          + "level INTEGER NOT NULL DEFAULT 60, class_id INTEGER NOT NULL DEFAULT 1, "
          + "gold INTEGER NOT NULL, dia INTEGER NOT NULL, updated_at TEXT)");
      st.execute("INSERT INTO game_character(id, name, account_id, gold, dia) VALUES (7001, 'PermJewelHero', 7001, 20000, 0)");
      String expireDdl = withExpireCol ? ", expire_time TEXT" : "";
      st.execute("CREATE TABLE character_inventory("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
          + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
          + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
          + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
          + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
          + "stack_count INTEGER NOT NULL DEFAULT 1, equipped INTEGER NOT NULL DEFAULT 0, "
          + "tab INTEGER NOT NULL DEFAULT 0" + expireDdl + ")");
    }
  }

  private static long insertJewelItem(
      Database db, int charId, int tab, int slot, String itemId, int stack,
      String expireTime, boolean withExpireCol) throws Exception {
    String sql = withExpireCol
        ? "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab, expire_time) VALUES (?, ?, ?, ?, 0, ?, 0, ?, 0, ?, ?)"
        : "INSERT INTO character_inventory(character_id, slot_key, slot_index, item_serial, item_serial_hi, item_id, item_row_id, stack_count, equipped, tab) VALUES (?, ?, ?, ?, 0, ?, 0, ?, 0, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
      ps.setInt(1, charId);
      ps.setInt(2, 21346 + slot);
      ps.setInt(3, slot);
      ps.setLong(4, charId * 1000L + tab * 100L + slot + 1);
      ps.setString(5, itemId);
      ps.setInt(6, stack);
      ps.setInt(7, tab);
      if (withExpireCol) {
        ps.setString(8, expireTime);
      }
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        return keys.next() ? keys.getLong(1) : 0L;
      }
    }
  }

  private static void seedStarTables(Database db, boolean withExpireCol) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute("INSERT INTO game_character(id, gold, dia, updated_at) VALUES (7001, 20000, 0, datetime('now'))");
      if (withExpireCol) {
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, "
            + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
        st.execute("INSERT INTO character_inventory VALUES "
            + "(50001, 7001, 0, 0, 'WEAPON_STAR_01', 1, 0, NULL),"
            + "(60001, 7001, 2, 0, 'MAT_STAR_PIECE', 5, 0, '" + TIMED_EXPIRED + "'),"
            + "(60002, 7001, 2, 1, 'MAT_STAR_PIECE', 5, 0, '" + TIMED_FUTURE + "'),"
            + "(60003, 7001, 2, 2, 'MAT_STAR_UP', 5, 0, '" + TIMED_EXPIRED + "'),"
            + "(60004, 7001, 2, 3, 'MAT_STAR_UP', 5, 0, '" + TIMED_FUTURE + "')");
      } else {
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, "
            + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
            + "equipped INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO character_inventory VALUES "
            + "(50001, 7001, 0, 0, 'WEAPON_STAR_01', 1, 0),"
            + "(60001, 7001, 2, 0, 'MAT_STAR_PIECE', 4, 0),"
            + "(60003, 7001, 2, 2, 'MAT_STAR_UP', 3, 0)");
      }
    }
  }

  private static void seedDiceTables(Database db, boolean withExpireCol) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
      st.execute("INSERT INTO game_character(id, gold, dia, updated_at) VALUES (7001, 20000, 0, datetime('now'))");
      if (withExpireCol) {
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, "
            + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
            + "equipped INTEGER NOT NULL DEFAULT 0, expire_time TEXT)");
        st.execute("INSERT INTO character_inventory VALUES "
            + "(1001, 7001, 0, 0, 'Item_Dice_Perm_01', 1, 1, NULL),"
            + "(2001, 7001, 1, 0, 'Mat_Dice_Stone', 5, 0, '" + TIMED_EXPIRED + "'),"
            + "(2002, 7001, 1, 1, 'Mat_Dice_Stone', 5, 0, '" + TIMED_FUTURE + "')");
      } else {
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, tab INTEGER NOT NULL DEFAULT 0, "
            + "slot_index INTEGER NOT NULL, item_id TEXT NOT NULL, stack_count INTEGER NOT NULL DEFAULT 1, "
            + "equipped INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO character_inventory VALUES "
            + "(1001, 7001, 0, 0, 'Item_Dice_Perm_01', 1, 1),"
            + "(2001, 7001, 1, 0, 'Mat_Dice_Stone', 3, 0)");
      }
    }
  }

  private static StarEngraveRuleCatalog.RuleSet sampleStarRuleSet() {
    StarEngraveRuleCatalog.PieceRule piece = new StarEngraveRuleCatalog.PieceRule(
        2, 1000L, List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_PIECE", 2)), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule up = new StarEngraveRuleCatalog.LevelUpRule(
        2000L, List.of(new StarEngraveRuleCatalog.MaterialCost("MAT_STAR_UP", 3)));
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, piece, up)));
  }

  private static Path writeJewelXmlFixture(Path baseDir) throws Exception {
    Path dbDir = baseDir.resolve("Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(itemDir.resolve("EquipmentJewelSocketInfo.xml"),
        "<EquipmentJewelSocketInfo>"
            + "<SocketRule EquipmentItemId=\"Weapon_Test_01\" SocketIndex=\"0\" InitialShapeId=\"Shape_Circle_Lv1\""
            + " MaterialItemId=\"Mat_Drill_01\" MaterialCount=\"1\" GoldCost=\"1000\"/>"
            + "<SocketUpgradeRule FromShapeId=\"Shape_Circle_Lv1\" ToShapeId=\"Shape_Circle_Lv2\""
            + " MaterialItemId=\"Mat_Polish_01\" MaterialCount=\"1\" GoldCost=\"1500\"/>"
            + "</EquipmentJewelSocketInfo>",
        StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("JewelInfo.xml"), "<JewelInfo/>", StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("EnchantJewelCombineInfo.xml"), "<EnchantJewelCombineInfo/>", StandardCharsets.UTF_8);
    return dbDir;
  }

  private static void writeDiceXmlFixture(Path resourceDir) throws Exception {
    Path dbDir = resourceDir.resolve("Common/Database");
    Path itemDir = dbDir.resolve("Item");
    Files.createDirectories(itemDir);
    Files.writeString(dbDir.resolve("EventOptionInfoList.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<EventOptionInfoList>"
            + "<EventOptionInfo><EventOptionId value=\"EVT_OPT_ATK_01\"/></EventOptionInfo>"
            + "<EventOptionInfo><EventOptionId value=\"EVT_OPT_HP_02\"/></EventOptionInfo>"
            + "</EventOptionInfoList>",
        StandardCharsets.UTF_8);
    Files.writeString(itemDir.resolve("DiceInfo.xml"),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
            + "<DiceInfoList><DiceInfo>"
            + "<ItemId value=\"Item_Dice_Perm_01\"/><MaterialItemId value=\"Mat_Dice_Stone\"/>"
            + "<MaterialCount value=\"3\"/><GoldCost value=\"2000\"/><OptionSlotCount value=\"2\"/>"
            + "<AllowLock value=\"false\"/><MaxLockCount value=\"0\"/>"
            + "<EventOptionPool><Option EventOptionId=\"EVT_OPT_ATK_01\" Weight=\"50\"/>"
            + "<Option EventOptionId=\"EVT_OPT_HP_02\" Weight=\"50\"/></EventOptionPool>"
            + "</DiceInfo></DiceInfoList>",
        StandardCharsets.UTF_8);
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("perm-mat-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static long queryGold(Database db, int charId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static int queryRowStack(Database db, long rowId) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countTableRows(Database db, String table) throws Exception {
    P12WaveRouter.flushBatchEngine(db);
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : -1;
    }
  }

  private static int intVal(Map<String, Object> map, String key) {
    Object val = map.get(key);
    return val instanceof Number n ? n.intValue() : -1;
  }

  private static void check(boolean cond, String label) {
    assertions++;
    if (!cond) {
      throw new AssertionError("PermanentMaterialValidationRegression 失败: " + label);
    }
  }

  private static void cleanupDir(Path dir) {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ignored) {
          // 临时测试目录清理尽力而为
        }
      });
    } catch (Exception ignored) {
      // 临时测试目录清理尽力而为
    }
  }
}
