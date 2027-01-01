// 【模块职责】验证双边面对面交易 SHA-256 全属性快照哈希铁锁与状态机/冷却/身份加固。
// 【上游入口与下游输出】直接覆盖 TradeEscrowBook、TradeOfferEdits、TradeSettlements 与 StockTradeSettlement。
// 【线程模型与不变量】所有用例使用独立临时 SQLite 库，验证单字节篡改 100% 拦截及资产/余额严格守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动交易快照字段或冷却策略后运行本测试与 build.py。

package org.jfzr.hardening;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12SocialService.TradeEscrowState;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class L145TradeSnapshotHashTest {
  private static int checks = 0;

  public static void main(String[] args) throws Exception {
    testNormalBilateralMultiItemAndCurrencyTrade();
    testOfferEditsInvalidateHashAndResetCooldown();
    testSingleByteTamperInterception100Percent();
    testMinimalTableWithoutOptionalColumns();
    testFailClosedOnMissingLockedSnapshotHash();
    testHashFailureDoesNotPersistLockedStatus();
    testStateMachineAndCooldownGuards();
    System.out.println("PASS L145TradeSnapshotHashTest checks=" + checks);
  }

  private static void testNormalBilateralMultiItemAndCurrencyTrade() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-normal-");
    try (Database db = new Database(dir.resolve("normal.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(1, 0, 1, 5));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(500, 200));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 40));

        String tradeId = P12SocialService.currentTrade(1).tradeId();
        backdateOfferUpdatedMs(tradeId, 4000L);
        Map<String, Object> firstRes = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
        check("Alice".equals(firstRes.get("Confirmer")), "正常多件交易首次确认成功");
        String lockedHash = lockedSnapshotHashMap().get(tradeId);
        check(lockedHash != null && lockedHash.length() == 64, "锁单后生成 64 位 SHA-256 快照哈希");

        Map<String, Object> secondRes = dispatch(
            dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(offerVersion(tradeId)));
        check(Integer.valueOf(0).equals(secondRes.get("Result")), "正常多件+金钻交易原子提交成功");
        check(lockedSnapshotHashMap().get(tradeId) == null, "提交后清理 LOCKED_SNAPSHOT_HASH");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 9600L, "Alice 金币精确守恒");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10400L, "Bob 金币精确守恒");
        check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 838L, "Alice 钻石含税守恒");
        check(scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1150L, "Bob 钻石含税守恒");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
            "Alice 强化武器 1001 移交 Bob");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1002") == 2L,
            "Alice 堆叠药水 1002 移交 Bob");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L,
            "Bob 强化防具 2001 移交 Alice");
        check(scalar(db, "SELECT character_id FROM character_item_enchants WHERE enchant_id='ENCH_ATK_1'")
            == 2L, "附魔元数据随装备迁移至 Bob");
        check(scalar(db, "SELECT character_id FROM p12_item_jewel_sockets WHERE primary_jewel_id='J_RED'")
            == 2L, "宝石槽元数据随装备迁移至 Bob");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testOfferEditsInvalidateHashAndResetCooldown() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-invalidate-");
    try (Database db = new Database(dir.resolve("invalidate.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        String tradeId = P12SocialService.currentTrade(1).tradeId();

        // 1. handleTradePutGold 清空哈希并刷新冷却
        lockedSnapshotHashMap().put(tradeId, "a".repeat(64));
        offerUpdatedMsMap().put(tradeId, 1L);
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0));
        check(lockedSnapshotHashMap().get(tradeId) == null, "PutGold 清空 LOCKED_SNAPSHOT_HASH");
        check(offerUpdatedMsMap().get(tradeId) > 1L, "PutGold 刷新 OFFER_UPDATED_MS");

        // 2. appendEscrowItem 清空哈希并刷新冷却
        lockedSnapshotHashMap().put(tradeId, "b".repeat(64));
        offerUpdatedMsMap().put(tradeId, 1L);
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        check(lockedSnapshotHashMap().get(tradeId) == null, "PutItem 清空 LOCKED_SNAPSHOT_HASH");
        check(offerUpdatedMsMap().get(tradeId) > 1L, "PutItem 刷新 OFFER_UPDATED_MS");

        // 3. registerPartnerEscrow 清空哈希与首次确认人并刷新冷却
        lockedSnapshotHashMap().put(tradeId, "c".repeat(64));
        firstApproverMap().put(tradeId, 1);
        offerUpdatedMsMap().put(tradeId, 1L);
        check(P12SocialService.registerPartnerEscrow(dao, 1, 2, 50L, Set.of(2001L)),
            "registerPartnerEscrow 成功更新对方托管");
        check(lockedSnapshotHashMap().get(tradeId) == null,
            "registerPartnerEscrow 清空 LOCKED_SNAPSHOT_HASH");
        check(firstApproverMap().get(tradeId) == null,
            "registerPartnerEscrow 清空 FIRST_APPROVER");
        check(offerUpdatedMsMap().get(tradeId) > 1L,
            "registerPartnerEscrow 刷新 OFFER_UPDATED_MS");

        dispatch(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testSingleByteTamperInterception100Percent() throws Exception {
    String[] tamperCases = {
        "UID", "ITEM_ID", "STACK_COUNT", "ENHANCE_LEVEL", "OPTION_CHOICE",
        "DURABILITY", "IS_BOUND", "TAB", "ENCHANT", "ENCHANT_GRADE",
        "ENCHANT_STAT_KEY", "ENCHANT_INCREASE_TYPE", "ENCHANT_STAT_VALUE",
        "ENCHANT_RELATIVE_RATE", "ENCHANT_MARKET_PRODUCT_ID",
        "EQUIP_STATUS_VALUE", "EQUIP_STATUS_SOURCE",
        "DYE", "GIVEN_NAME", "ENHANCE_PITY",
        "JEWEL_SOCKET", "GOLD", "DIA"
    };
    int intercepted = 0;
    for (String kind : tamperCases) {
      if (runTamperCase(kind)) {
        intercepted++;
      }
    }
    check(intercepted == tamperCases.length,
        "全部 " + tamperCases.length + " 类单字节篡改拦截率必须严格为 100%");
  }

  private static boolean runTamperCase(String kind) throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-tamper-" + kind.toLowerCase() + "-");
    try (Database db = new Database(dir.resolve("tamper.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(1, 0, 1, 5));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(500, 200));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 40));

        String tradeId = P12SocialService.currentTrade(1).tradeId();
        backdateOfferUpdatedMs(tradeId, 4000L);
        dispatch(dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
        check("LOCKED".equals(P12SocialService.currentTrade(1).status()), kind + " 锁单成功");
        check(lockedSnapshotHashMap().get(tradeId) != null, kind + " 已生成锁单快照哈希");

        applySingleByteTamper(db, tradeId, kind);

        Map<String, Object> secondRes = dispatch(
            dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(offerVersion(tradeId)));
        boolean rejected = Integer.valueOf(1).equals(secondRes.get("Result"));
        check(rejected, "篡改 " + kind + " 后最终确认必须被拦截");
        check(lockedSnapshotHashMap().get(tradeId) == null, "篡改 " + kind + " 拦截后清理快照哈希");
        check("ROLLED_BACK".equals(dao.loadTradeEscrowState(tradeId)),
            "篡改 " + kind + " 后托管状态落库为 ROLLED_BACK");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 10000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10000L,
            "篡改 " + kind + " 回滚后双方金币 100% 守恒");
        check(scalar(db, "SELECT dia FROM game_character WHERE id=1") == 1000L
            && scalar(db, "SELECT dia FROM game_character WHERE id=2") == 1000L,
            "篡改 " + kind + " 回滚后双方钻石 100% 守恒");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE id=1") == 1L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE id=2") == 1L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE id=3") == 2L,
            "篡改 " + kind + " 回滚后双方物品归属 100% 守恒");
        return rejected;
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void applySingleByteTamper(Database db, String tradeId, String kind)
      throws Exception {
    switch (kind) {
      case "UID" -> exec(db, "UPDATE character_inventory SET item_serial=1009 WHERE id=1");
      case "ITEM_ID" -> exec(db, "UPDATE character_inventory SET item_id='Equip_Blade_02' WHERE id=1");
      case "STACK_COUNT" -> exec(db, "UPDATE character_inventory SET stack_count=6 WHERE id=2");
      case "ENHANCE_LEVEL" -> exec(db, "UPDATE character_inventory SET enhance_level=6 WHERE id=1");
      case "OPTION_CHOICE" -> exec(db, "UPDATE character_inventory SET option_choice='ATK+11' WHERE id=1");
      case "DURABILITY" -> exec(db, "UPDATE character_inventory SET durability=99.5 WHERE id=1");
      case "IS_BOUND" -> exec(db, "UPDATE character_inventory SET is_bound=1 WHERE id=1");
      case "TAB" -> exec(db, "UPDATE character_inventory SET tab=1 WHERE id=1");
      case "ENCHANT" -> exec(db,
          "UPDATE character_item_enchants SET enchant_id='ENCH_ATK_2' WHERE inventory_id=1");
      case "ENCHANT_GRADE" -> exec(db,
          "UPDATE character_item_enchants SET grade='EPIC' WHERE inventory_id=1");
      case "ENCHANT_STAT_KEY" -> exec(db,
          "UPDATE character_item_enchants SET stat_key='CRIT' WHERE inventory_id=1");
      case "ENCHANT_INCREASE_TYPE" -> exec(db,
          "UPDATE character_item_enchants SET increase_type='PERCENT' WHERE inventory_id=1");
      case "ENCHANT_STAT_VALUE" -> exec(db,
          "UPDATE character_item_enchants SET stat_value=15.5 WHERE inventory_id=1");
      case "ENCHANT_RELATIVE_RATE" -> exec(db,
          "UPDATE character_item_enchants SET relative_rate=0.25 WHERE inventory_id=1");
      case "ENCHANT_MARKET_PRODUCT_ID" -> exec(db,
          "UPDATE character_item_enchants SET market_product_id=999 WHERE inventory_id=1");
      case "EQUIP_STATUS_VALUE" -> exec(db,
          "UPDATE equipment_instance_status SET value=250.5 WHERE instance_id=1");
      case "EQUIP_STATUS_SOURCE" -> exec(db,
          "UPDATE equipment_instance_status SET source='TAMPER' WHERE instance_id=1");
      case "DYE" -> exec(db,
          "UPDATE p3_dye SET color=16711680 WHERE instance=1 AND channel=0");
      case "GIVEN_NAME" -> exec(db,
          "UPDATE p12_equipment_given_name SET given_name='FakeBlade' WHERE character_id=1 AND item_serial=1001");
      case "ENHANCE_PITY" -> exec(db,
          "UPDATE economy_enhance_pity SET misses=12 WHERE instance_id=1");
      case "JEWEL_SOCKET" -> exec(db,
          "UPDATE p12_item_jewel_sockets SET primary_jewel_id='J_BLK' WHERE item_row_id=1");
      case "GOLD" -> {
        exec(db, "UPDATE p12_trade_escrow SET gold_a=501 WHERE trade_id='" + tradeId + "'");
        tamperInMemoryCurrency(tradeId, 501L, 200L);
      }
      case "DIA" -> {
        exec(db, "UPDATE p12_trade_escrow SET dia_a=201 WHERE trade_id='" + tradeId + "'");
        tamperInMemoryCurrency(tradeId, 500L, 201L);
      }
      default -> throw new IllegalArgumentException("Unknown tamper kind: " + kind);
    }
  }

  private static void tamperInMemoryCurrency(String tradeId, long goldA, long diaA)
      throws Exception {
    ConcurrentHashMap<String, TradeEscrowState> trades = tradesByIdMap();
    trades.computeIfPresent(tradeId, (id, cur) -> new TradeEscrowState(
        cur.tradeId(), cur.initiatorId(), cur.partnerId(), cur.targetName(),
        goldA, diaA, cur.partnerGold(), cur.partnerDia(),
        cur.itemsA(), cur.itemsB(), cur.status()));
  }

  private static void testMinimalTableWithoutOptionalColumns() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-minimal-");
    try (Database db = new Database(dir.resolve("minimal.db").toString(), SoloBalance.VANILLA)) {
      try {
        exec(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, updated_at TEXT)");
        exec(db, "CREATE TABLE character_inventory ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
            + "item_id TEXT NOT NULL, stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
        exec(db, "CREATE TABLE equipment_instance_status ("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, "
            + "status_key TEXT NOT NULL, value REAL NOT NULL, "
            + "PRIMARY KEY(instance_id, kind, status_key))");
        exec(db, "CREATE TABLE character_item_enchants ("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
            + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "enchant_id TEXT NOT NULL, applied_at INTEGER NOT NULL)");
        exec(db, "INSERT INTO game_character(id,name,gold,dia) VALUES (1,'Alice',1000,100),(2,'Bob',1000,100)");
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,item_id,stack_count,equipped) "
            + "VALUES (1,1,0,5001,0,'Basic_Sword',1,0),(2,1,0,6001,0,'Basic_Shield',1,0)");
        exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value) "
            + "VALUES (1,'BASE','ATK',120.0)");
        exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,applied_at) "
            + "VALUES (1,1,0,'MIN_ENCH',1000)");

        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(50, 0));

        String tradeId = P12SocialService.currentTrade(1).tradeId();
        backdateOfferUpdatedMs(tradeId, 4000L);
        dispatch(dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
        check(lockedSnapshotHashMap().get(tradeId) != null, "缺列最小表(含缺 source 列)正常生成快照哈希");
        Map<String, Object> commit = dispatch(
            dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(offerVersion(tradeId)));
        check(Integer.valueOf(0).equals(commit.get("Result")),
            "缺列最小表交易正常原子提交: commit=" + commit + " state=" + dao.loadTradeEscrowState(tradeId));
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=5001") == 2L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=6001") == 1L,
            "缺列最小表双边物品交换正确");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testFailClosedOnMissingLockedSnapshotHash() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-failclosed-");
    try (Database db = new Database(dir.resolve("failclosed.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(500, 100));

        String tradeId = P12SocialService.currentTrade(1).tradeId();
        backdateOfferUpdatedMs(tradeId, 4000L);
        dispatch(dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
        check("LOCKED".equals(P12SocialService.currentTrade(1).status()), "fail-closed 前置锁单成功");

        // 1. 人工清空内存 LOCKED_SNAPSHOT_HASH 后直接触发 StockTradeSettlement 结算必须 fail-closed 抛出异常且零变动
        TradeEscrowState beforeSnap = P12SocialService.currentTrade(1);
        TradeEscrowState afterSnap = new TradeEscrowState(
            beforeSnap.tradeId(), beforeSnap.initiatorId(), beforeSnap.partnerId(),
            beforeSnap.targetName(), beforeSnap.partnerGold(), beforeSnap.partnerDia(),
            beforeSnap.gold(), beforeSnap.dia(), beforeSnap.itemsB(), beforeSnap.itemsA(), "COMMITTED");
        lockedSnapshotHashMap().remove(tradeId);
        boolean threwIllegalState = false;
        try {
          P12StockSaveBridge.commitBilateralTradeAtomic(
              dao, beforeSnap, afterSnap, "2001", "1001");
        } catch (IllegalStateException expected) {
          threwIllegalState = expected.getMessage() != null
              && expected.getMessage().contains("Missing locked snapshot hash");
        }
        check(threwIllegalState, "缺失 LOCKED_SNAPSHOT_HASH 直调结算必须 fail-closed 抛出 IllegalStateException");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 10000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10000L,
            "fail-closed 直调拒绝后双方金币零变动");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE id=1") == 1L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE id=3") == 2L,
            "fail-closed 直调拒绝后双方背包零变动");

        // 2. 通过 OP_TRADE_SECOND_CONFIRM 触发结算同样被 fail-closed 拒绝并回滚托管状态
        Map<String, Object> secondRes = dispatch(
            dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(offerVersion(tradeId)));
        check(Integer.valueOf(1).equals(secondRes.get("Result")),
            "清空 LOCKED_SNAPSHOT_HASH 后二确必须被 fail-closed 拒绝");
        check("ROLLED_BACK".equals(dao.loadTradeEscrowState(tradeId)),
            "fail-closed 拒绝后托管落库 ROLLED_BACK");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 10000L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10000L,
            "fail-closed 二确拒绝后双方金币零变动");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE id=1") == 1L
            && scalar(db, "SELECT character_id FROM character_inventory WHERE id=3") == 2L,
            "fail-closed 二确拒绝后双方背包零变动");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testHashFailureDoesNotPersistLockedStatus() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-hashfail-");
    try (Database db = new Database(dir.resolve("hashfail.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");

        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
        dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));

        String tradeId = P12SocialService.currentTrade(1).tradeId();
        backdateOfferUpdatedMs(tradeId, 4000L);

        // 注入锁单哈希计算异常：删除托管物品行导致 computeSnapshotHash 抛出 BusinessRejectionException
        exec(db, "DELETE FROM character_inventory WHERE id=1");
        Map<String, Object> firstRes = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
        check(Integer.valueOf(1).equals(firstRes.get("Result")),
            "哈希计算失败时首次确认必须返回失败 Result=1");
        check(lockedSnapshotHashMap().get(tradeId) == null,
            "哈希计算失败时不写入 LOCKED_SNAPSHOT_HASH");
        check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "哈希计算失败时内存交易状态保持 ESCROW 不进入 LOCKED");
        check(!"LOCKED".equals(dao.loadTradeEscrowState(tradeId)),
            "哈希计算失败时 DB 中 p12_trade_escrow.state 绝不停留在 LOCKED");

        dispatch(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testStateMachineAndCooldownGuards() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-l145-guards-");
    try (Database db = new Database(dir.resolve("guards.db").toString(), SoloBalance.VANILLA)) {
      try {
        initFullSchema(db);
        seedStandardTradeData(db);
        var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");
        Session carol = makeSession(3, "Carol");

        // (a) 0ms / 负值 / 过小冷却配置被钳位至最小安全下限 (>= 1000ms)
        Class<?> settlementsCls = Class.forName("org.jfzr.feature.TradeSettlements");
        Method resolveCooldown = settlementsCls.getDeclaredMethod("resolveConfirmCooldownMs");
        resolveCooldown.setAccessible(true);
        for (String badVal : new String[]{"0", "-10", "100", "499"}) {
          System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, badVal);
          try {
            long resolved = (Long) resolveCooldown.invoke(null);
            check(resolved >= TradeTransactionService.MIN_CONFIRM_COOLDOWN_MS,
                "冷却配置 " + badVal + " 被钳位至最小安全下限: " + resolved);
          } finally {
            System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
          }
        }

        // (b) handleTradeAnswer 拒绝非 partnerId (发起方自身与第三方 Carol)
        dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        Class<?> editsCls = Class.forName("org.jfzr.feature.TradeOfferEdits");
        Method answer5 = editsCls.getDeclaredMethod(
            "handleTradeAnswer", P12WaveStateDao.class, int.class, String.class, byte[].class, Map.class);
        answer5.setAccessible(true);
        Method appendItem = editsCls.getDeclaredMethod(
            "appendEscrowItem", TradeEscrowState.class, boolean.class, long.class);
        appendItem.setAccessible(true);

        // 先模拟 partnerId=2 已绑定到 PENDING 单，但调用方为 Alice(1) 或 Carol(3)
        tradesByIdMap().computeIfPresent(tradeId, (id, cur) -> new TradeEscrowState(
            cur.tradeId(), cur.initiatorId(), 2, cur.targetName(),
            cur.gold(), cur.dia(), cur.partnerGold(), cur.partnerDia(),
            cur.itemsA(), cur.itemsB(), "PENDING"));
        answer5.invoke(null, dao, 1, tradeId, u32s(0), new HashMap<String, Object>());
        check("PENDING".equals(P12SocialService.currentTrade(1).status()),
            "发起方 Alice(1) 越权调用 handleTradeAnswer 被拒绝");
        answer5.invoke(null, dao, 3, tradeId, u32s(0), new HashMap<String, Object>());
        check("PENDING".equals(P12SocialService.currentTrade(1).status()),
            "第三方 Carol(3) 越权调用 handleTradeAnswer 被拒绝");
        dispatch(dao, alice, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check("PENDING".equals(P12SocialService.currentTrade(1).status()),
            "Alice 经由 P12SocialService 发 OP_TRADE_ANSWER 被拒绝");
        dispatch(dao, carol, P12SocialService.OP_TRADE_ANSWER, u32s(0));
        check("PENDING".equals(P12SocialService.currentTrade(1).status()),
            "Carol 经由 P12SocialService 发 OP_TRADE_ANSWER 被拒绝");

        // (c) appendEscrowItem 拒绝 PENDING / LOCKED / COMMITTED / ROLLED_BACK 越权转态
        TradeEscrowState pendingState = P12SocialService.currentTrade(1);
        TradeEscrowState afterPendingPut =
            (TradeEscrowState) appendItem.invoke(null, pendingState, false, 1001L);
        check("PENDING".equals(afterPendingPut.status()) && afterPendingPut.itemsA().isEmpty(),
            "PENDING 态 appendEscrowItem 被拒绝且不升格为 ESCROW");
        for (String blocked : new String[]{"LOCKED", "COMMITTED", "ROLLED_BACK"}) {
          TradeEscrowState s = new TradeEscrowState(
              "tr-guard-" + blocked, 1, 2, "Bob", 0L, 0L, 0L, 0L, Set.of(), Set.of(), blocked);
          TradeEscrowState after = (TradeEscrowState) appendItem.invoke(null, s, false, 1001L);
          check(blocked.equals(after.status()) && after.itemsA().isEmpty(),
              blocked + " 态 appendEscrowItem 被拒绝");
        }

        // 仅 partnerId=2 本人应答才转为 OPEN
        answer5.invoke(null, dao, 2, tradeId, u32s(0), new HashMap<String, Object>());
        check("OPEN".equals(P12SocialService.currentTrade(1).status()),
            "partnerId=2 本人应答后转为 OPEN");

        // 真实冷却拦截验证：即使设置 confirmCooldownMs=0，改价后立即确认仍被拦截
        System.setProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP, "0");
        try {
          dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0));
          Map<String, Object> earlyConfirm = dispatch(
              dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
          check(Integer.valueOf(1).equals(earlyConfirm.get("Result"))
              && earlyConfirm.get("CooldownMs") instanceof Long ms && ms > 0L,
              "0ms 冷却配置下改价后立即首次确认被 1000ms 下限拦截");
          check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
              "冷却拦截后交易仍保持 ESCROW 未锁单");
          Thread.sleep(1050L);
          Map<String, Object> afterCooldown = dispatch(
              dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(offerVersion(tradeId)));
          check("Alice".equals(afterCooldown.get("Confirmer"))
              && "LOCKED".equals(P12SocialService.currentTrade(1).status()),
              "等待最小冷却窗口结束后首次确认成功锁单");
        } finally {
          System.clearProperty(TradeTransactionService.CONFIRM_COOLDOWN_MS_PROP);
        }
        dispatch(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void initFullSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 60, updated_at TEXT)");
    exec(db, "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1)");
    exec(db, "CREATE TABLE character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
        + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
        + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
        + "enhance_level INTEGER DEFAULT 0, option_choice TEXT DEFAULT '', "
        + "is_bound INTEGER DEFAULT 0, expire_time TEXT, tab INTEGER DEFAULT 0)");
    exec(db, "CREATE TABLE character_item_enchants ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "inventory_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "enchant_id TEXT NOT NULL, scroll_item_id TEXT NOT NULL, "
        + "grade TEXT NOT NULL DEFAULT '', stat_key TEXT NOT NULL DEFAULT '', "
        + "increase_type TEXT NOT NULL DEFAULT 'PLUS', stat_value REAL NOT NULL DEFAULT 0.0, "
        + "relative_rate REAL NOT NULL DEFAULT 0.0, market_product_id INTEGER NOT NULL DEFAULT 0, "
        + "applied_at INTEGER NOT NULL)");
    exec(db, "CREATE TABLE equipment_instance_status ("
        + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, "
        + "status_key TEXT NOT NULL, value REAL NOT NULL, source TEXT NOT NULL, "
        + "PRIMARY KEY(instance_id, kind, status_key))");
    exec(db, "CREATE TABLE p3_dye ("
        + "instance INTEGER NOT NULL, channel INTEGER NOT NULL, color INTEGER NOT NULL, "
        + "PRIMARY KEY(instance, channel))");
    exec(db, "CREATE TABLE p12_equipment_given_name ("
        + "character_id INTEGER NOT NULL, item_serial INTEGER NOT NULL, "
        + "given_name TEXT NOT NULL, updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY(character_id, item_serial))");
    exec(db, "CREATE TABLE economy_enhance_pity ("
        + "instance_id INTEGER PRIMARY KEY, item_uid INTEGER NOT NULL UNIQUE, "
        + "level INTEGER NOT NULL, misses INTEGER NOT NULL)");
    exec(db, "CREATE TABLE p12_item_jewel_sockets ("
        + "character_id INTEGER NOT NULL, item_row_id INTEGER NOT NULL, "
        + "socket_count INTEGER NOT NULL DEFAULT 0, primary_socket_shape_id TEXT NOT NULL DEFAULT '', "
        + "secondary_socket_shape_id TEXT NOT NULL DEFAULT '', primary_jewel_id TEXT NOT NULL DEFAULT '', "
        + "secondary_jewel_id TEXT NOT NULL DEFAULT '', updated_at INTEGER NOT NULL, "
        + "PRIMARY KEY (character_id, item_row_id))");
  }

  private static void seedStandardTradeData(Database db) throws Exception {
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
        + "(1,'Alice',10000,1000,60),(2,'Bob',10000,1000,60),(3,'Carol',10000,1000,60)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,MaxStackCount) VALUES "
        + "(10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',1),"
        + "(11,'Potion_Hp_01','NONE','CONSUME_TAB','020101',99),"
        + "(12,'Equip_Armor_01','NONE','EQUIPMENT_TAB','010201',1)");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,option_choice,is_bound,tab) VALUES "
        + "(1,1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,7,'ATK+10',0,0),"
        + "(2,1,2,1,1002,0,'Potion_Hp_01',11,'NORMAL',100.0,5,0,0,'',0,0),"
        + "(3,2,1,0,2001,0,'Equip_Armor_01',12,'RARE',95.0,1,0,5,'DEF+8',0,0)");
    exec(db, "INSERT INTO character_item_enchants(character_id,inventory_id,slot_index,enchant_id,"
        + "scroll_item_id,grade,stat_key,increase_type,stat_value,relative_rate,market_product_id,applied_at) "
        + "VALUES (1,1,0,'ENCH_ATK_1','SCROLL_1','RARE','ATK','PLUS',12.5,0.1,101,1000)");
    exec(db, "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) "
        + "VALUES (1,'BASE','ATK',200.0,'DEFAULT')");
    exec(db, "INSERT INTO p3_dye(instance,channel,color) VALUES (1,0,65280)");
    exec(db, "INSERT INTO p12_equipment_given_name(character_id,item_serial,given_name,updated_at) "
        + "VALUES (1,1001,'Excalibur',1000)");
    exec(db, "INSERT INTO economy_enhance_pity(instance_id,item_uid,level,misses) "
        + "VALUES (1,1001,7,3)");
    exec(db, "INSERT INTO p12_item_jewel_sockets(character_id,item_row_id,socket_count,primary_socket_shape_id,"
        + "secondary_socket_shape_id,primary_jewel_id,secondary_jewel_id,updated_at) "
        + "VALUES (1,1,2,'CIRCLE','STAR','J_RED','J_BLUE',1000)");
  }

  private static Session makeSession(int charId, String name) {
    Session session = new Session("l145-" + charId, null, null);
    session.account(name);
    session.characterId(charId);
    session.playerSerial(charId + 100);
    return session;
  }

  private static Map<String, Object> dispatch(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> overrides = new HashMap<>();
    P12SocialService.handleWave3(
        dao, session.characterId(), session, "TradeSystem", new Packet(opcode, body), overrides);
    return overrides;
  }

  private static byte[] u32s(int... values) {
    PacketWriter writer = new PacketWriter();
    for (int v : values) {
      writer.u32(v);
    }
    return writer.toByteArray();
  }

  private static void backdateOfferUpdatedMs(String tradeId, long deltaMs) throws Exception {
    offerUpdatedMsMap().put(tradeId, System.currentTimeMillis() - deltaMs);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, String> lockedSnapshotHashMap() throws Exception {
    return (ConcurrentHashMap<String, String>) tradeBookField("LOCKED_SNAPSHOT_HASH");
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, Integer> firstApproverMap() throws Exception {
    return (ConcurrentHashMap<String, Integer>) tradeBookField("FIRST_APPROVER");
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, Integer> offerVersionMap() throws Exception {
    return (ConcurrentHashMap<String, Integer>) tradeBookField("OFFER_VERSION");
  }

  private static int offerVersion(String tradeId) throws Exception {
    return offerVersionMap().getOrDefault(tradeId, 0);
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, Long> offerUpdatedMsMap() throws Exception {
    return (ConcurrentHashMap<String, Long>) tradeBookField("OFFER_UPDATED_MS");
  }

  @SuppressWarnings("unchecked")
  private static ConcurrentHashMap<String, TradeEscrowState> tradesByIdMap() throws Exception {
    return (ConcurrentHashMap<String, TradeEscrowState>) tradeBookField("TRADES_BY_ID");
  }

  private static Object tradeBookField(String name) throws Exception {
    Field f = Class.forName("org.jfzr.feature.TradeEscrowBook").getDeclaredField(name);
    f.setAccessible(true);
    return f.get(null);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean condition, String message) {
    checks++;
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
  }
}
