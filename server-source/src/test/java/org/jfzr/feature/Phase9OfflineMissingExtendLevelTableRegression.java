// 【模块职责】回归验证 Phase9Offline.redeemLegacyGoods 缺少 InventoryExtendLevelInfo 静态表时的降级守卫与恢复契约。
// 【上游入口与下游输出】在独立临时 SQLite 库中调用 touchAndSettleForOnlineSession 与 touchAndSettleOnSessionActive，断言离线金币、水位、p9_goods 与背包入库结果。
// 【线程模型与不变量】严禁触碰正式库；单线程顺序验证缺表跳过、补表后兑现及空表/错源表仍按原契约抛 IllegalStateException 并回滚整笔事务。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9Offline.redeemLegacyGoods 或 InventoryCapacityDao 后运行 python3 server-source/build.py 并执行本回归类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class Phase9OfflineMissingExtendLevelTableRegression {
  private static int assertions;

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static final class MutableClock extends Clock {
    long epochSec = 1_745_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSec);
    }
  }

  private Phase9OfflineMissingExtendLevelTableRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void expectIllegalState(ThrowingRunnable action, String msg) throws Exception {
    try {
      action.run();
    } catch (IllegalStateException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("FAIL: expected IllegalStateException - " + msg);
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        var st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Database openMinimalDbWithoutExtendLevelTable(Path dbPath) throws Exception {
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Database db = new Database(dbPath.toString(), SoloBalance.from(props));
    db.applySchema();
    Phase9Endgame.install(db);
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
            + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
            + "InventoryTab TEXT DEFAULT 'MATERIAL', MaxPossessionLimit INTEGER DEFAULT 0, "
            + "EquipInfo_MaxDurability REAL DEFAULT 100.0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
            + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
            + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
            + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
            + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
            + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
            + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
            + "created_at INTEGER DEFAULT 0)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS inventory_tab_map("
            + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, "
            + "name_cn TEXT NOT NULL, evidence TEXT)");
    exec(
        db,
        "INSERT OR IGNORE INTO inventory_tab_map VALUES "
            + "(3,'ROLE','MATERIAL','材料',''),"
            + "(10,'ACCOUNT','ACCOUNT_WAREHOUSE','账号仓库','')");
    exec(
        db,
        "INSERT OR IGNORE INTO ItemInfo(row_id,Id,SellPrice,PriceCategory,Grade,ItemLevel,"
            + "CanSellTotheShop,MaxStackCount,InventoryTab,MaxPossessionLimit,EquipInfo_MaxDurability) "
            + "VALUES (9001,'Material_LegacyGem',10,'GOLD','NORMAL',1,'YES',10,'MATERIAL',0,100.0),"
            + "(9003,'Account_LegacyToken',10,'GOLD','NORMAL',1,'YES',10,'ACCOUNT_WAREHOUSE',0,100.0)");
    exec(
        db,
        "INSERT INTO account(id,login) VALUES"
            + "(1,'acc1'),(2,'acc2'),(3,'acc3'),(4,'acc4'),(5,'acc5')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
            + "(11,1,0,'OnlineRoleHero',10,60,5000),"
            + "(12,2,0,'ActiveRoleHero',10,60,5000),"
            + "(13,3,0,'NonRoleHero',10,60,5000),"
            + "(14,4,0,'EmptyCfgHero',10,60,5000),"
            + "(15,5,0,'WrongSrcHero',10,60,5000)");
    return db;
  }

  private static void verifyMissingTableRoleTabOnline(
      Database db, Path dir, MutableClock clock, long t0) throws Exception {
    clock.epochSec = t0;
    Phase9Endgame game = new Phase9Endgame(db, 11L, dir.toString(), clock);
    var init = Phase9Offline.touchAndSettleForOnlineSession(game);
    check(init.summary().initializedWatermark(), "场景1A: 首次在线结算应初始化水位");

    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(11,'Material_LegacyGem',3)");
    clock.epochSec = t0 + 1800L;
    var res = Phase9Offline.touchAndSettleForOnlineSession(game);
    check(res.summary().redeemedGoodsCount() == 0, "场景1A: 缺表时在线入口应跳过商品兑换");
    check(res.summary().settlement().goldGranted() == 300L, "场景1A: 缺表时在线入口应正常发放 300 离线金币");
    check(res.goldAfter() == 5300L, "场景1A: 在线入口返回 goldAfter 应为 5300");
    check(res.inventoryChanges().isEmpty(), "场景1A: 跳过兑换时不应产生背包变更");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 5300L, "场景1A: 落库金币应为 5300");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=11") == t0 + 1800L,
        "场景1A: last_settle_at 应推进至 t0 + 1800");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=11 AND item='Material_LegacyGem'") == 3L,
        "场景1A: 未兑现的 p9_goods 数量应保持原值 3");
  }

  private static void verifyMissingTableRoleTabSessionActive(
      Database db, Path dir, MutableClock clock, long t0) throws Exception {
    clock.epochSec = t0;
    Phase9Endgame game = new Phase9Endgame(db, 12L, dir.toString(), clock);
    var init = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(init.initializedWatermark(), "场景1B: 首次激活入口应初始化水位");

    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(12,'Material_LegacyGem',4)");
    clock.epochSec = t0 + 1800L;
    var summary = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(summary.redeemedGoodsCount() == 0, "场景1B: 缺表时激活入口应跳过商品兑换");
    check(summary.settlement().goldGranted() == 300L, "场景1B: 缺表时激活入口应正常发放 300 离线金币");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=12") == 5300L, "场景1B: 落库金币应为 5300");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=12") == t0 + 1800L,
        "场景1B: last_settle_at 应推进至 t0 + 1800");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=12 AND item='Material_LegacyGem'") == 4L,
        "场景1B: 未兑现的 p9_goods 数量应保持原值 4");
  }

  private static void verifyMissingTableNonRoleTab(
      Database db, Path dir, MutableClock clock, long t0) throws Exception {
    clock.epochSec = t0;
    Phase9Endgame game = new Phase9Endgame(db, 13L, dir.toString(), clock);
    Phase9Offline.touchAndSettleForOnlineSession(game);

    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(13,'Account_LegacyToken',2)");
    clock.epochSec = t0 + 1800L;
    var res = Phase9Offline.touchAndSettleForOnlineSession(game);
    check(res.summary().redeemedGoodsCount() == 0, "场景2: 缺表且仅非 ROLE 页签商品时同样统一跳过兑换");
    check(res.summary().settlement().goldGranted() == 300L, "场景2: 非 ROLE 页签缺表时仍正常提交 300 金币");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=13") == 5300L, "场景2: 落库金币应为 5300");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=13") == t0 + 1800L,
        "场景2: last_settle_at 应推进至 t0 + 1800");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=13 AND item='Account_LegacyToken'") == 2L,
        "场景2: 非 ROLE 页签 p9_goods 应保留原值 2");
  }

  private static void verifyRecoveryAfterCreatingExtendTable(
      Database db, Path dir, MutableClock clock, long t0) throws Exception {
    exec(
        db,
        "CREATE TABLE InventoryExtendLevelInfo("
            + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'GeneralInfo_CN.xml')");

    clock.epochSec = t0 + 3600L;
    Phase9Endgame game = new Phase9Endgame(db, 11L, dir.toString(), clock);
    var res = Phase9Offline.touchAndSettleForOnlineSession(game);
    check(res.summary().redeemedGoodsCount() == 3, "场景3: 补表后再次结算应兑现先前保留的 3 个商品");
    check(res.summary().settlement().goldGranted() == 300L, "场景3: 补表后应继续正常发放 300 离线金币");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=11") == 5600L, "场景3: 落库金币应累加至 5600");
    check(
        scalar(
                db,
                "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
                    + "WHERE character_id=11 AND item_id='Material_LegacyGem'")
            == 3L,
        "场景3: character_inventory 应收到 Material_LegacyGem x3");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=11 AND item='Material_LegacyGem'") == 0L,
        "场景3: 兑现完成后 p9_goods.n 应扣减为 0");
    check(!res.inventoryChanges().isEmpty(), "场景3: 兑现成功应返回对应背包增量变更");
  }

  private static void verifyCorruptedExtendTableRollsBack(
      Database db, Path dir, MutableClock clock, long t0) throws Exception {
    exec(db, "DELETE FROM InventoryExtendLevelInfo");
    clock.epochSec = t0;
    Phase9Endgame emptyCfgGame = new Phase9Endgame(db, 14L, dir.toString(), clock);
    Phase9Offline.touchAndSettleForOnlineSession(emptyCfgGame);
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(14,'Material_LegacyGem',2)");

    clock.epochSec = t0 + 1800L;
    expectIllegalState(
        () -> Phase9Offline.touchAndSettleForOnlineSession(emptyCfgGame),
        "场景4A: 空 InventoryExtendLevelInfo 表应抛出 IllegalStateException");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=14") == 5000L, "场景4A: 空表异常应回滚金币");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=14") == t0,
        "场景4A: 空表异常应回滚 last_settle_at");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=14 AND item='Material_LegacyGem'") == 2L,
        "场景4A: 空表异常应保持 p9_goods 不变");

    exec(db, "INSERT INTO InventoryExtendLevelInfo VALUES(1,24,0,'OtherFile.xml')");
    clock.epochSec = t0;
    Phase9Endgame wrongSrcGame = new Phase9Endgame(db, 15L, dir.toString(), clock);
    Phase9Offline.touchAndSettleOnSessionActive(wrongSrcGame);
    exec(db, "INSERT INTO p9_goods(owner,item,n) VALUES(15,'Material_LegacyGem',2)");

    clock.epochSec = t0 + 1800L;
    expectIllegalState(
        () -> Phase9Offline.touchAndSettleOnSessionActive(wrongSrcGame),
        "场景4B: 缺少 GeneralInfo_CN.xml 行应抛出 IllegalStateException");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=15") == 5000L, "场景4B: 错源表异常应回滚金币");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=15") == t0,
        "场景4B: 错源表异常应回滚 last_settle_at");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=15 AND item='Material_LegacyGem'") == 2L,
        "场景4B: 错源表异常应保持 p9_goods 不变");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-offline-extend-guard-reg-");
    Path dbPath = dir.resolve("test.db");
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    try (Database db = openMinimalDbWithoutExtendLevelTable(dbPath)) {
      verifyMissingTableRoleTabOnline(db, dir, clock, t0);
      verifyMissingTableRoleTabSessionActive(db, dir, clock, t0);
      verifyMissingTableNonRoleTab(db, dir, clock, t0);
      verifyRecoveryAfterCreatingExtendTable(db, dir, clock, t0);
      verifyCorruptedExtendTableRollsBack(db, dir, clock, t0);
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
    System.out.println(
        "PASS: Phase9OfflineMissingExtendLevelTableRegression (" + assertions + " assertions)");
  }
}
