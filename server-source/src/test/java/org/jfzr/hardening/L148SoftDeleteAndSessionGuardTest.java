// 【模块职责】验证五处背包/装备/解锁写入口的软删拦截、会话归属门禁与死亡态背包整理拦截。
// 【上游入口与下游输出】隔离临时 SQLite 夹具驱动 EquipSlotUnlockService、FeatureDb、EquipmentActions 与 InventoryActions。
// 【线程模型与不变量】单线程隔离临时库，不触碰真实存档；软删、未选中、非归属与死亡态均拒绝且零写库副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 java -ea 运行 org.jfzr.hardening.L148SoftDeleteAndSessionGuardTest。

package org.jfzr.hardening;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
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
import java.util.Properties;
import java.util.stream.Stream;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.EquipSlotUnlockService;
import org.jfzr.feature.EquipmentActions;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.InventoryActions;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.EquipmentActionCodec;
import org.jfzr.protocol.InventoryActionCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L148SoftDeleteAndSessionGuardTest {
  private static final int ACTIVE_CHAR = 1001;
  private static final int DELETED_CHAR = 1002;
  private static final int MISSING_CHAR = 9999;
  private static final String OWNER_ACC = "owner_acc";
  private static final String OTHER_ACC = "other_acc";
  private static int assertions;

  private L148SoftDeleteAndSessionGuardTest() {}

  public static void main(String[] args) throws Exception {
    Path tempRoot = Files.createTempDirectory("l148-soft-delete-session-guard-");
    String prevResourceDir = System.getProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP);
    try {
      verifyEquipSlotUnlockSoftDeleteGuard(tempRoot.resolve("unlock"));
      verifyCashStorageClaimSoftDeleteGuard(tempRoot.resolve("storage"));
      verifyInventoryBagSwapSoftDeleteGuard(tempRoot.resolve("bagswap"));
      verifyEquipmentAndInventoryActionGuards(tempRoot.resolve("actions"));
      System.out.println(
          "{\"l148SoftDeleteAndSessionGuardAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      restoreProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, prevResourceDir);
      deleteTree(tempRoot);
    }
  }

  // ==================== 1. EquipSlotUnlockService ====================

  private static void verifyEquipSlotUnlockSoftDeleteGuard(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path costFile = dir.resolve(EquipSlotUnlockService.COST_TABLE_FILE);
    Files.writeString(
        costFile,
        "required_unlock\trequired_level\tticket_item_id\tticket_count\tgold_cost\n"
            + "BELT\t40\tBeltTicket\t1\t5000\n",
        StandardCharsets.UTF_8);
    System.setProperty(EquipSlotUnlockService.RESOURCE_DIR_PROP, dir.toString());

    // 1A. Schema with delete_at: soft-deleted rejected with zero side effects, active succeeds.
    try (Database db = new Database(dir.resolve("unlock-modern.sqlite").toString())) {
      seedUnlockSchema(db, true);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Packet pkt = new Packet(0x5722, unlockBody(0, 20));

      Session deletedSession = makeSession(DELETED_CHAR, OWNER_ACC, null);
      Map<String, Object> delOv = new LinkedHashMap<>();
      EquipSlotUnlockService.handleUnlockEquipSlot(dao, DELETED_CHAR, deletedSession, pkt, delOv);
      check(Integer.valueOf(1).equals(delOv.get("Result")), "软删角色解锁装备槽必须返回 Result=1");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=" + DELETED_CHAR) == 50000L,
          "软删角色解锁被拒后金币不得扣减");
      check(scalar(db, "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id="
          + DELETED_CHAR) == 2L, "软删角色解锁被拒后券数不得扣减");
      check(scalar(db, "SELECT COUNT(*) FROM character_quest_equip_unlock WHERE character_id="
          + DELETED_CHAR) == 0L, "软删角色解锁被拒后不得写入解锁表");

      Session activeSession = makeSession(ACTIVE_CHAR, OWNER_ACC, null);
      Map<String, Object> okOv = new LinkedHashMap<>();
      EquipSlotUnlockService.handleUnlockEquipSlot(dao, ACTIVE_CHAR, activeSession, pkt, okOv);
      check(Integer.valueOf(0).equals(okOv.get("Result")), "活跃未删角色解锁装备槽应成功 Result=0");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=" + ACTIVE_CHAR) == 45000L,
          "活跃角色解锁应扣减 5000 金币");
      check(scalar(db, "SELECT COUNT(*) FROM character_quest_equip_unlock WHERE character_id="
          + ACTIVE_CHAR + " AND equip_part='BELT'") == 1L, "活跃角色应写入解锁记录");
    }

    // 1B. Legacy schema without delete_at column: active character still succeeds.
    try (Database db = new Database(dir.resolve("unlock-legacy.sqlite").toString())) {
      seedUnlockSchema(db, false);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session activeSession = makeSession(ACTIVE_CHAR, OWNER_ACC, null);
      Map<String, Object> okOv = new LinkedHashMap<>();
      EquipSlotUnlockService.handleUnlockEquipSlot(
          dao, ACTIVE_CHAR, activeSession, new Packet(0x5722, unlockBody(0, 20)), okOv);
      check(Integer.valueOf(0).equals(okOv.get("Result")), "无 delete_at 旧表活跃角色解锁应兼容通过");
    }
  }

  private static void seedUnlockSchema(Database db, boolean withDeleteAt) throws Exception {
    String delCol = withDeleteAt ? ", delete_at TEXT" : "";
    exec(db,
        "CREATE TABLE equipment_slot_map(tab_index INT, slot_index INT, enabled INT, required_unlock TEXT)",
        "INSERT INTO equipment_slot_map VALUES(0, 20, 1, 'BELT')",
        "CREATE TABLE character_quest_equip_unlock(character_id INT, equip_part TEXT, source_quest TEXT,"
            + " PRIMARY KEY(character_id, equip_part))",
        "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, gold INT, dia INT, updated_at TEXT"
            + delCol + ")",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, tab INT, slot_index INT,"
            + " item_id TEXT, stack_count INT, equipped INT, expire_time TEXT)");
    if (withDeleteAt) {
      exec(db,
          "INSERT INTO game_character VALUES(" + ACTIVE_CHAR + ", 50, 50000, 0, '', NULL)",
          "INSERT INTO game_character VALUES(" + DELETED_CHAR + ", 50, 50000, 0, '', '2026-01-01T00:00:00')");
    } else {
      exec(db, "INSERT INTO game_character VALUES(" + ACTIVE_CHAR + ", 50, 50000, 0, '')");
    }
    exec(db,
        "INSERT INTO character_inventory VALUES(1, " + ACTIVE_CHAR + ", 0, 0, 'BeltTicket', 2, 0, '')",
        "INSERT INTO character_inventory VALUES(2, " + DELETED_CHAR + ", 0, 0, 'BeltTicket', 2, 0, '')");
  }

  // ==================== 2. InventoryStorageStore ====================

  private static void verifyCashStorageClaimSoftDeleteGuard(Path dir) throws Exception {
    Files.createDirectories(dir);

    // 2A. Schema with delete_at: soft-deleted & missing rejected, active succeeds.
    try (Database db = new Database(dir.resolve("storage-modern.sqlite").toString())) {
      seedStorageSchema(db, true, true);
      FeatureDb featureDb = new FeatureDb(db);

      FeatureDb.ClaimTransfer delClaim = featureDb.claimToInventory(DELETED_CHAR, 8002L, 1);
      check("NO_ITEM".equals(delClaim.code()) && delClaim.changes().isEmpty(),
          "软删角色领取保存箱必须返回 NO_ITEM 且零变更，实际: " + delClaim);
      check(featureDb.inventory(DELETED_CHAR).isEmpty(), "软删角色领取被拒后背包零新增");
      check("STORED".equals(scalarText(db, "SELECT status FROM character_cash_storage WHERE id=8002")),
          "软删角色领取回滚后保存箱状态仍为 STORED");

      FeatureDb.ClaimTransfer missingClaim = featureDb.claimToInventory(MISSING_CHAR, 8003L, 1);
      check("NO_ITEM".equals(missingClaim.code()) && missingClaim.changes().isEmpty(),
          "不存在角色领取保存箱必须返回 NO_ITEM");

      FeatureDb.ClaimTransfer okClaim = featureDb.claimToInventory(ACTIVE_CHAR, 8001L, 1);
      check("OK".equals(okClaim.code()) && okClaim.changes().size() == 1,
          "活跃角色领取保存箱应成功，实际: " + okClaim);
      check("CLAIMED".equals(scalarText(db, "SELECT status FROM character_cash_storage WHERE id=8001")),
          "活跃角色领取后状态应更新为 CLAIMED");
    }

    // 2B. Minimal game_character schema without delete_at column: legacy compatibility preserved.
    try (Database db = new Database(dir.resolve("storage-minimal.sqlite").toString())) {
      seedStorageSchema(db, true, false);
      FeatureDb featureDb = new FeatureDb(db);
      FeatureDb.ClaimTransfer okClaim = featureDb.claimToInventory(ACTIVE_CHAR, 8001L, 1);
      check("OK".equals(okClaim.code()) && okClaim.changes().size() == 1,
          "无 delete_at 列的精简 game_character 夹具保存箱领取应兼容通过");
    }
  }

  private static void seedStorageSchema(Database db, boolean hasCharTable, boolean withDeleteAt)
      throws Exception {
    exec(db,
        "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, MaxStackCount INT,"
            + " InventoryTab TEXT, Grade TEXT, EquipInfo_MaxDurability TEXT)",
        "INSERT INTO ItemInfo VALUES(1, 'CashPotion', 10, 'BAG', 'LOW', '100')",
        "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)",
        "INSERT INTO inventory_tab_map VALUES('BAG', 1, 'ROLE')",
        "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)",
        "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1, 8, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, slot_key INT, slot_index INT,"
            + " item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT,"
            + " durability REAL, stack_count INT, equipped INT, tab INT, option_choice TEXT)",
        "CREATE TABLE character_cash_storage(id INTEGER PRIMARY KEY, character_id INT, item_row_id INT,"
            + " item_id TEXT, product_id TEXT, status TEXT, purchased_at TEXT, claimed_at TEXT,"
            + " tab TEXT, slot_index INT, stack_count INT)",
        "INSERT INTO character_cash_storage VALUES"
            + "(8001, " + ACTIVE_CHAR + ", 1, 'CashPotion', 'P1', 'STORED', '', NULL, 'PURCHASE', 0, 3),"
            + "(8002, " + DELETED_CHAR + ", 1, 'CashPotion', 'P1', 'STORED', '', NULL, 'PURCHASE', 0, 3),"
            + "(8003, " + MISSING_CHAR + ", 1, 'CashPotion', 'P1', 'STORED', '', NULL, 'PURCHASE', 0, 3)");
    if (hasCharTable) {
      String delCol = withDeleteAt ? ", delete_at TEXT" : "";
      exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT" + delCol + ")");
      if (withDeleteAt) {
        exec(db,
            "INSERT INTO game_character VALUES(" + ACTIVE_CHAR + ", 10, NULL)",
            "INSERT INTO game_character VALUES(" + DELETED_CHAR + ", 10, '2026-01-01T00:00:00')");
      } else {
        exec(db, "INSERT INTO game_character VALUES(" + ACTIVE_CHAR + ", 10)");
      }
    }
  }

  // ==================== 3. InventoryBagStore ====================

  private static void verifyInventoryBagSwapSoftDeleteGuard(Path dir) throws Exception {
    Files.createDirectories(dir);
    try (Database db = new Database(dir.resolve("bagswap.sqlite").toString())) {
      exec(db,
          "CREATE TABLE inventory_tab_map(code TEXT, tab_value INT, scope TEXT)",
          "INSERT INTO inventory_tab_map VALUES('BAG', 2, 'ROLE')",
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, level INT, delete_at TEXT)",
          "INSERT INTO game_character VALUES(" + ACTIVE_CHAR + ", 10, ''),"
              + "(" + DELETED_CHAR + ", 10, '2026-01-01T00:00:00')",
          "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)",
          "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel, SlotSize, CashInventoryNumber, src_file)",
          "INSERT INTO InventoryExtendLevelInfo VALUES(1, '8', 0, 'GeneralInfo_CN.xml')",
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INT, slot_key INT,"
              + " slot_index INT, item_serial INT, item_row_id INT, item_id TEXT, tab INT,"
              + " equipped INT, stack_count INT, option_choice TEXT)",
          "INSERT INTO character_inventory VALUES"
              + "(10, " + ACTIVE_CHAR + ", 0, 0, 100, 1, 'ActiveSword', 2, 0, 1, ''),"
              + "(11, " + DELETED_CHAR + ", 0, 0, 101, 1, 'DeletedSword', 2, 0, 1, '')");
      FeatureDb featureDb = new FeatureDb(db);

      boolean deletedRejected = false;
      try {
        featureDb.swapSlots(DELETED_CHAR, 2, 0, 1);
      } catch (IllegalArgumentException expected) {
        deletedRejected = true;
      }
      check(deletedRejected, "软删角色背包换槽必须抛出 IllegalArgumentException");
      check(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=11") == 0L,
          "软删角色换槽被拒后槽位不得变化");

      boolean missingRejected = false;
      try {
        featureDb.swapSlots(MISSING_CHAR, 2, 0, 1);
      } catch (IllegalArgumentException expected) {
        missingRejected = true;
      }
      check(missingRejected, "不存在角色背包换槽必须抛出 IllegalArgumentException");

      FeatureDb.SlotMove moved = featureDb.swapSlots(ACTIVE_CHAR, 2, 0, 1);
      check(moved.target() != null && moved.target().slot() == 1, "活跃角色换槽应正常提交");
      check(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=10") == 1L,
          "活跃角色换槽后新槽位为 1");
    }
  }

  // ==================== 4 & 5. EquipmentActions & InventoryActions ====================

  private static void verifyEquipmentAndInventoryActionGuards(Path dir) throws Exception {
    Files.createDirectories(dir);
    Path dbPath = dir.resolve("actions.sqlite");
    Path resourceRoot = resolveResourceRoot();
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "false");
    SoloBalance solo = SoloBalance.from(props);

    try (Database db = new Database(dbPath.toString(), solo)) {
      seedActionsDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (GameContext ctx = newGameContext(config, db)) {
        verifyEquipmentActionsGuards(ctx, db);
        verifyInventoryActionsGuards(ctx, db);
      }
    }
  }

  private static void verifyEquipmentActionsGuards(GameContext ctx, Database db) throws Exception {
    EquipmentActions actions = new EquipmentActions(ctx);
    Packet equipPkt = new Packet(EquipmentActionCodec.EQUIP, equipBody("BASIC", 0, "EQUIPMENT_TAB", 2));

    // Unselected session (characterId = 0)
    checkEquipRejected(actions, makeSession(0, OWNER_ACC, new EmbeddedChannel()), equipPkt, 7, "未选中会话穿戴");
    // Unowned session (wrong account pointing at ACTIVE_CHAR)
    checkEquipRejected(actions, makeSession(ACTIVE_CHAR, OTHER_ACC, new EmbeddedChannel()), equipPkt, 7, "非归属会话穿戴");
    // Soft-deleted character session
    checkEquipRejected(actions, makeSession(DELETED_CHAR, OWNER_ACC, new EmbeddedChannel()), equipPkt, 7, "软删角色穿戴");

    check(scalar(db, "SELECT COUNT(*) FROM character_equipment") == 0L,
        "非法会话穿戴被拒后 character_equipment 必须为零写入");
    check(scalar(db, "SELECT equipped FROM character_inventory WHERE id=501") == 0L,
        "活跃角色物品未被非法会话穿戴");
    check(scalar(db, "SELECT equipped FROM character_inventory WHERE id=502") == 0L,
        "软删角色物品未被穿戴");

    // Owned active session succeeds
    EmbeddedChannel okCh = new EmbeddedChannel();
    try {
      Session okSession = makeSession(ACTIVE_CHAR, OWNER_ACC, okCh);
      okSession.combatPlayerHp(100.0);
      check(actions.onPacket(okSession, equipPkt), "活跃归属会话穿戴应被处理");
      List<Integer> res = drainFirstU32(okCh, EquipmentActionCodec.EQUIP_RESULT);
      check(res.equals(List.of(0)), "活跃归属会话穿戴应返回 0，实际: " + res);
      check(scalar(db, "SELECT equipped FROM character_inventory WHERE id=501") == 1L,
          "活跃归属会话穿戴应更新 equipped=1");
    } finally {
      okCh.finishAndReleaseAll();
    }
  }

  private static void verifyInventoryActionsGuards(GameContext ctx, Database db) throws Exception {
    InventoryActions actions = new InventoryActions(ctx);
    Packet sortPkt = new Packet(InventoryActionCodec.SORT_REQUEST, sortBody(1, 0, 3));
    Packet removePkt = new Packet(InventoryActionCodec.REMOVE_REQUEST, removeBody("BAG", 0, 1));

    // sort: unselected, unowned, soft-deleted, and dead all rejected with result=1
    checkSortRejected(actions, makeSession(0, OWNER_ACC, new EmbeddedChannel()), sortPkt, "未选中会话整理");
    checkSortRejected(actions, makeSession(ACTIVE_CHAR, OTHER_ACC, new EmbeddedChannel()), sortPkt, "非归属会话整理");
    checkSortRejected(actions, makeSession(DELETED_CHAR, OWNER_ACC, new EmbeddedChannel()), sortPkt, "软删角色整理");

    EmbeddedChannel deadSortCh = new EmbeddedChannel();
    Session deadSortSession = makeSession(ACTIVE_CHAR, OWNER_ACC, deadSortCh);
    deadSortSession.combatPlayerHp(0.0);
    checkSortRejected(actions, deadSortSession, sortPkt, "死亡态会话整理");

    check(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=601") == 0L,
        "所有非法及死亡态整理均不得移动活跃角色物品");
    check(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=602") == 0L,
        "软删角色整理不得移动物品");

    // remove: unselected, unowned, soft-deleted rejected with flag=4; dead rejected with flag=2
    checkRemoveRejected(actions, makeSession(0, OWNER_ACC, new EmbeddedChannel()), removePkt, 4, "未选中会话丢弃");
    checkRemoveRejected(actions, makeSession(ACTIVE_CHAR, OTHER_ACC, new EmbeddedChannel()), removePkt, 4, "非归属会话丢弃");
    checkRemoveRejected(actions, makeSession(DELETED_CHAR, OWNER_ACC, new EmbeddedChannel()), removePkt, 4, "软删角色丢弃");

    EmbeddedChannel deadRemCh = new EmbeddedChannel();
    Session deadRemSession = makeSession(ACTIVE_CHAR, OWNER_ACC, deadRemCh);
    deadRemSession.combatPlayerHp(0.0);
    checkRemoveRejected(actions, deadRemSession, removePkt, 2, "死亡态会话丢弃");

    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=601") == 5L,
        "非法及死亡态丢弃不得扣减活跃角色堆叠");
    check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=602") == 5L,
        "软删角色丢弃不得扣减堆叠");

    // Owned alive session: sort succeeds (0 -> 3), then remove at slot 3 succeeds (5 -> 4)
    EmbeddedChannel aliveCh = new EmbeddedChannel();
    try {
      Session aliveSession = makeSession(ACTIVE_CHAR, OWNER_ACC, aliveCh);
      aliveSession.combatPlayerHp(100.0);
      actions.handle(aliveSession, sortPkt);
      List<Integer> sortRes = drainSortResultCode(aliveCh);
      check(sortRes.equals(List.of(0)), "存活归属会话整理应返回 0，实际: " + sortRes);
      check(scalar(db, "SELECT slot_index FROM character_inventory WHERE id=601") == 3L,
          "存活归属会话整理应将物品移至槽 3");

      Packet removeAt3 = new Packet(InventoryActionCodec.REMOVE_REQUEST, removeBody("BAG", 3, 1));
      actions.handle(aliveSession, removeAt3);
      check(scalar(db, "SELECT stack_count FROM character_inventory WHERE id=601") == 4L,
          "存活归属会话丢弃应将堆叠从 5 扣至 4");
    } finally {
      aliveCh.finishAndReleaseAll();
    }
  }

  private static void checkEquipRejected(
      EquipmentActions actions, Session session, Packet pkt, int expectedCode, String label) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    try {
      check(actions.onPacket(session, pkt), label + " 应被处理");
      List<Integer> res = drainFirstU32(ch, EquipmentActionCodec.EQUIP_RESULT);
      check(res.equals(List.of(expectedCode)), label + " 应返回 " + expectedCode + "，实际: " + res);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void checkSortRejected(
      InventoryActions actions, Session session, Packet pkt, String label) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    try {
      actions.handle(session, pkt);
      List<Integer> res = drainSortResultCode(ch);
      check(res.equals(List.of(1)), label + " 应返回结果码 1，实际: " + res);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void checkRemoveRejected(
      InventoryActions actions, Session session, Packet pkt, int expectedCode, String label) {
    EmbeddedChannel ch = (EmbeddedChannel) session.channel();
    try {
      actions.handle(session, pkt);
      List<Integer> res = drainFirstU32(ch, InventoryActionCodec.REMOVE_RESULT);
      check(res.equals(List.of(expectedCode)), label + " 应返回 " + expectedCode + "，实际: " + res);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void seedActionsDatabase(Database db) throws Exception {
    db.applySchema();
    exec(db,
        "INSERT OR IGNORE INTO account(id, login, password_hash) VALUES(1, '" + OWNER_ACC + "', ''),"
            + "(2, '" + OTHER_ACC + "', '')",
        "INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, exp, delete_at) VALUES"
            + "(" + ACTIVE_CHAR + ", 1, 0, 'ActiveHero', 1, 20, 0, NULL),"
            + "(" + DELETED_CHAR + ", 1, 1, 'DeletedHero', 1, 20, 0, '2026-01-01T00:00:00')",
        "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo(ExpandLevel INT, SlotSize INT,"
            + " CashInventoryNumber INT, src_file TEXT)",
        "INSERT INTO InventoryExtendLevelInfo VALUES(1, 16, 0, 'GeneralInfo_CN.xml')",
        "CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, scope TEXT, tab_value INT)",
        "INSERT INTO inventory_tab_map VALUES('BAG', 'ROLE', 1), ('EQUIPMENT_TAB', 'ROLE', 4)",
        "CREATE TABLE IF NOT EXISTS equipment_slot_map(slot TEXT, required_unlock TEXT, inventory_tab TEXT,"
            + " equip_tab TEXT, slot_index INT, tab_index INT, enabled INT)",
        "INSERT INTO equipment_slot_map VALUES('HEAD', '', 'EQUIPMENT_TAB', 'BASIC', 0, 0, 1)",
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT,"
            + " EquipInfo_EquipPart TEXT, EquipInfo_EquipCategory TEXT, EquipInfo_LimitLevel TEXT,"
            + " StatusCondition_key TEXT, Discardable TEXT)",
        "INSERT INTO ItemInfo VALUES(1, 'BasicHat', 'EQUIPMENT_TAB', 'HEAD', 'ARMOR', '(1,99)', '', 'true'),"
            + "(2, 'BagOre', 'BAG', '', '', '', '', 'true')",
        "CREATE TABLE IF NOT EXISTS ClassInfo(ClassType INT, EquipCategories TEXT)",
        "INSERT INTO ClassInfo VALUES(1, 'ARMOR')",
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INTEGER PRIMARY KEY, paid_expand_level INT)",
        "CREATE TABLE IF NOT EXISTS character_equipment(character_id INT, slot TEXT, equip_id INT,"
            + " instance_id INT, source TEXT, updated_at INT, PRIMARY KEY(character_id, slot))",
        "CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY, character_id INT,"
            + " slot_key INT, slot_index INT, item_serial INT, item_serial_hi INT DEFAULT 0,"
            + " item_id TEXT, item_row_id INT, grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100.0,"
            + " stack_count INT DEFAULT 1, equipped INT DEFAULT 0, tab INT DEFAULT 0,"
            + " option_choice TEXT DEFAULT '', expire_time TEXT)",
        "INSERT INTO character_inventory(id, character_id, slot_key, slot_index, item_serial, item_serial_hi,"
            + " item_id, item_row_id, grade, durability, stack_count, equipped, tab, option_choice) VALUES"
            + "(501, " + ACTIVE_CHAR + ", 2, 2, 501, 0, 'BasicHat', 1, 'LOW', 100.0, 1, 0, 4, ''),"
            + "(502, " + DELETED_CHAR + ", 2, 2, 502, 0, 'BasicHat', 1, 'LOW', 100.0, 1, 0, 4, ''),"
            + "(601, " + ACTIVE_CHAR + ", 0, 0, 601, 0, 'BagOre', 2, 'LOW', 100.0, 5, 0, 1, ''),"
            + "(602, " + DELETED_CHAR + ", 0, 0, 602, 0, 'BagOre', 2, 'LOW', 100.0, 5, 0, 1, '')");
  }

  // ==================== Wire & Fixture Helpers ====================

  private static byte[] unlockBody(int tabIndex, int slotIndex) {
    return new PacketWriter().u16(0).u32(0).u32(tabIndex).u16(slotIndex).toByteArray();
  }

  private static byte[] equipBody(String equipTab, int equipSlot, String invTab, int invSlot) {
    return new PacketWriter()
        .u16(equipTab.length() + 1).fixedUtf16(equipTab, equipTab.length() + 1)
        .u16(equipSlot)
        .u16(invTab.length() + 1).fixedUtf16(invTab, invTab.length() + 1)
        .u16(invSlot)
        .toByteArray();
  }

  private static byte[] sortBody(int tab, int src, int dst) {
    return new PacketWriter()
        .u32(tab)
        .u8(0)
        .u16(51319)
        .u16(14652)
        .u32(1)
        .fieldTag("item_0")
        .u16(45978)
        .u16(src)
        .u16(dst)
        .toByteArray();
  }

  private static byte[] removeBody(String tabName, int slot, int count) {
    return new PacketWriter()
        .u16(tabName.length() + 1).fixedUtf16(tabName, tabName.length() + 1)
        .u16(slot)
        .u16(count)
        .toByteArray();
  }

  private static List<Integer> drainFirstU32(EmbeddedChannel channel, int opcode) {
    channel.runPendingTasks();
    List<Integer> out = new ArrayList<>();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      try {
        while (buf.isReadable()) {
          int at = buf.readerIndex();
          int size = buf.getUnsignedShortLE(at);
          if (buf.getUnsignedShortLE(at + 4) == opcode && size >= 10) {
            out.add(buf.getIntLE(at + 6));
          }
          buf.skipBytes(size);
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static List<Integer> drainSortResultCode(EmbeddedChannel channel) {
    channel.runPendingTasks();
    List<Integer> out = new ArrayList<>();
    ByteBuf buf;
    while ((buf = channel.readOutbound()) != null) {
      try {
        while (buf.isReadable()) {
          int at = buf.readerIndex();
          int size = buf.getUnsignedShortLE(at);
          if (buf.getUnsignedShortLE(at + 4) == InventoryActionCodec.SORT_RESULT && size >= 10) {
            out.add(buf.getIntLE(at + size - 4));
          }
          buf.skipBytes(size);
        }
      } finally {
        buf.release();
      }
    }
    return out;
  }

  private static Session makeSession(int characterId, String account, EmbeddedChannel channel) {
    Session session = new Session("l148-guard-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static Path resolveResourceRoot() {
    Path direct = Path.of("resource-minimal").toAbsolutePath().normalize();
    if (Files.isDirectory(direct)) {
      return direct;
    }
    return Path.of("../resource-minimal").toAbsolutePath().normalize();
  }

  private static GameContext newGameContext(ServerConfig config, Database db) throws Exception {
    Constructor<GameContext> ctor =
        GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
    ctor.setAccessible(true);
    return ctor.newInstance(config, db);
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39238, 39236, 39235, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static void exec(Database db, String... sqls) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      for (String sql : sqls) {
        st.execute(sql);
      }
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "Query returned no row: " + sql);
      return rs.getLong(1);
    }
  }

  private static String scalarText(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      check(rs.next(), "Query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L148SoftDeleteAndSessionGuardTest failed: " + message);
    }
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
