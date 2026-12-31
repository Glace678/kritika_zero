// 【模块职责】实弹回归验证 L076 断线写锁吞错强结防御胶囊、多笔交易排空、快速重连与有界队列上限。
// 【上游入口与下游输出】独立运行于隔离 SQLite 库，验证 L076DisconnectCancelGuard 与 TradeTransactionService 协作。
// 【线程模型与不变量】使用真实 SQLite BEGIN IMMEDIATE 写锁复现 SQLITE_BUSY，验证拦截强结、自动补偿回滚与装备守恒。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改断线取消或二次确认守卫后运行本类并确认零断言失败。

package org.jfzr.redteam.race;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels.TradeSession;
import org.jfzr.economy.TradeTransactionService;
import org.jfzr.redteam.guards.L076DisconnectCancelGuard;

public final class TradeDoubleSpendRaceTest_PR1264 {
  private static final long ALICE_ID = 1L;
  private static final long BOB_ID = 2L;
  private static final long CAROL_ID = 3L;
  private static final long ALICE_EQUIP_UID = 7701L;
  private static int checks;

  private TradeDoubleSpendRaceTest_PR1264() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeDoubleSpendRaceTest checks=" + checks);
  }

  public static void runAll() throws Exception {
    testWriteLockDisconnectBlocksForceSettleAndCompensates();
    testMultiTradeDrainSolvesLimitOneLeak();
    testRapidReconnectDrainsPendingBeforeClearingFence();
    testBoundedQueueCapacityPreventsOomAndKeepsFence();
    testNormalOnlineTradeSettlementUnaffected();
  }

  private static void testWriteLockDisconnectBlocksForceSettleAndCompensates() throws Exception {
    L076DisconnectCancelGuard.resetForTesting();
    Path dir = Files.createTempDirectory("jfzr-l076-writelock-");
    Path dbPath = dir.resolve("l076-writelock.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, ALICE_ID, 0, ALICE_EQUIP_UID, 11);
      TradeSession session = trade.beginOpenTrade(ALICE_ID, BOB_ID, "Bob");
      trade.putItem(ALICE_ID, session.tradeId(), 0, 0, 1, ALICE_EQUIP_UID);
      TradeSession confirmed = trade.firstConfirm(ALICE_ID, session.tradeId(), session.version() + 1);
      check("FIRST_CONFIRMED".equals(confirmed.status()), "Alice 首次确认进入 FIRST_CONFIRMED");

      // 持有真实 SQLite BEGIN IMMEDIATE 写锁，复现高压写锁导致首次断线取消抛出 SQLITE_BUSY。
      try (Connection lockConn = openWriteLock(dbPath)) {
        boolean immediateOk =
            L076DisconnectCancelGuard.onDisconnectWithCompensation(
                db, ALICE_ID, fastBusyAwareCancel(dbPath, trade));
        check(!immediateOk, "SQLite 写锁期间首次断线取消失败并转入补偿队列");
        check(L076DisconnectCancelGuard.isFenced(ALICE_ID), "断线后 Alice 立即处于阻断栅栏内");
        check(
            L076DisconnectCancelGuard.fencedTimestampMillis(ALICE_ID) > 0L,
            "断线栅栏记录了有效时间戳");
        check(
            L076DisconnectCancelGuard.pendingCompensationCount() == 1,
            "补偿队列登记了 1 个待重试任务");

        // 模拟 Bob 在 Alice 断线后尝试调用 secondConfirmAndSettle 强行成交。
        boolean blocked = attemptGuardedSecondConfirm(trade, BOB_ID, confirmed);
        check(blocked, "Bob 强行调用 secondConfirmAndSettle 必须被 L076 栅栏拦截");
        check(
            "FIRST_CONFIRMED".equals(trade.getSession(session.tradeId()).status()),
            "拦截后交易仍未提交（非 COMMITTED）");

        // 释放写锁，允许后台补偿队列自动重试并回滚交易。
        releaseWriteLock(lockConn);
      }

      awaitCondition(() -> !L076DisconnectCancelGuard.isFenced(ALICE_ID), 3000L);
      TradeSession afterComp = trade.getSession(session.tradeId());
      check("ROLLED_BACK".equals(afterComp.status()), "写锁释放后补偿队列自动将交易回滚为 ROLLED_BACK");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=" + ALICE_EQUIP_UID) == 1L,
          "Alice 原装备完整退回背包");
      check(
          scalar(db, "SELECT enhance_level FROM character_inventory WHERE character_id=1 AND item_serial=" + ALICE_EQUIP_UID) == 11L,
          "Alice 退回装备强化等级保持不变");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=" + ALICE_EQUIP_UID) == 0L,
          "Bob 背包中不存在 Alice 装备");
      check(L076DisconnectCancelGuard.pendingCompensationCount() == 0, "补偿完成后队列清零");
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
    }
  }

  private static void testMultiTradeDrainSolvesLimitOneLeak() throws Exception {
    L076DisconnectCancelGuard.resetForTesting();
    Path dir = Files.createTempDirectory("jfzr-l076-limit1-");
    try (Database db = new Database(dir.resolve("l076-limit1.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, ALICE_ID, 0, 7702L, 7);
      TradeSession pendingInvite = trade.beginTrade(CAROL_ID, "Alice");
      TradeSession activeTrade = trade.beginOpenTrade(ALICE_ID, BOB_ID, "Bob");
      trade.putItem(ALICE_ID, activeTrade.tradeId(), 0, 0, 1, 7702L);
      trade.firstConfirm(ALICE_ID, activeTrade.tradeId(), activeTrade.version() + 1);

      boolean drained = L076DisconnectCancelGuard.onDisconnectWithCompensation(db, ALICE_ID);
      check(drained, "多笔交易断线排空成功");
      check(
          "ROLLED_BACK".equals(trade.getSession(pendingInvite.tradeId()).status()),
          "PENDING 交易邀请已被一并清理");
      check(
          "ROLLED_BACK".equals(trade.getSession(activeTrade.tradeId()).status()),
          "FIRST_CONFIRMED 活跃交易已被一并清理");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=1 AND item_serial=7702") == 1L,
          "多笔清理后 Alice 装备退回背包");
      check(!L076DisconnectCancelGuard.isFenced(ALICE_ID), "全部清理后解除栅栏");
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
    }
  }

  private static void testRapidReconnectDrainsPendingBeforeClearingFence() throws Exception {
    L076DisconnectCancelGuard.resetForTesting();
    Path dir = Files.createTempDirectory("jfzr-l076-reconnect-");
    Path dbPath = dir.resolve("l076-reconnect.db");
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, ALICE_ID, 0, 7703L, 5);
      TradeSession session = trade.beginOpenTrade(ALICE_ID, BOB_ID, "Bob");
      trade.putItem(ALICE_ID, session.tradeId(), 0, 0, 1, 7703L);
      trade.firstConfirm(ALICE_ID, session.tradeId(), session.version() + 1);

      try (Connection lockConn = openWriteLock(dbPath)) {
        boolean immediateOk =
            L076DisconnectCancelGuard.onDisconnectWithCompensation(
                db, ALICE_ID, fastBusyAwareCancel(dbPath, trade));
        check(!immediateOk, "写锁期间断线转入补偿队列");

        // 毫秒级快速重连：写锁尚未释放，禁止提前清除栅栏。
        boolean clearedWhileLocked = L076DisconnectCancelGuard.onReconnectClearFence(ALICE_ID);
        check(!clearedWhileLocked, "旧补偿任务未排空前，快速重连不得清除栅栏");
        check(L076DisconnectCancelGuard.isFenced(ALICE_ID), "栅栏保持生效");

        releaseWriteLock(lockConn);
      }

      boolean clearedAfterUnlock = L076DisconnectCancelGuard.onReconnectClearFence(ALICE_ID);
      check(clearedAfterUnlock, "写锁释放后，重连入口同步排空旧补偿并清除栅栏");
      check(!L076DisconnectCancelGuard.isFenced(ALICE_ID), "重连后栅栏已解除");
      check("ROLLED_BACK".equals(trade.getSession(session.tradeId()).status()), "旧交易已回滚");
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
    }
  }

  private static void testBoundedQueueCapacityPreventsOomAndKeepsFence() throws Exception {
    L076DisconnectCancelGuard.resetForTesting();
    L076DisconnectCancelGuard.setQueueCapacityForTesting(2);
    Path dir = Files.createTempDirectory("jfzr-l076-bounded-");
    try (Database db = new Database(dir.resolve("l076-bounded.db").toString(), SoloBalance.VANILLA)) {
      L076DisconnectCancelGuard.CancelAction alwaysBusy =
          (database, cid) -> {
            throw new SQLException("[SQLITE_BUSY] database is locked");
          };
      check(!L076DisconnectCancelGuard.onDisconnectWithCompensation(db, 101L, alwaysBusy), "第 1 个失败入队");
      check(!L076DisconnectCancelGuard.onDisconnectWithCompensation(db, 102L, alwaysBusy), "第 2 个失败入队");
      check(!L076DisconnectCancelGuard.onDisconnectWithCompensation(db, 103L, alwaysBusy), "第 3 个触发队列上限");

      check(L076DisconnectCancelGuard.pendingCompensationCount() == 2, "队列长度严格受限于上限 2");
      check(L076DisconnectCancelGuard.overflowRejectedCount() >= 1L, "溢出计数已记录");
      check(L076DisconnectCancelGuard.isFenced(103L), "队列满时仍保持 fail-closed 阻断栅栏");
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
    }
  }

  private static void testNormalOnlineTradeSettlementUnaffected() throws Exception {
    L076DisconnectCancelGuard.resetForTesting();
    Path dir = Files.createTempDirectory("jfzr-l076-normal-");
    try (Database db = new Database(dir.resolve("l076-normal.db").toString(), SoloBalance.VANILLA)) {
      initSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);

      seedEquip(db, ALICE_ID, 0, 7704L, 3);
      TradeSession session = trade.beginOpenTrade(ALICE_ID, BOB_ID, "Bob");
      trade.putItem(ALICE_ID, session.tradeId(), 0, 0, 1, 7704L);
      TradeSession confirmed = trade.firstConfirm(ALICE_ID, session.tradeId(), session.version() + 1);

      L076DisconnectCancelGuard.requireBothParticipantsOnline(confirmed.initiatorId(), confirmed.partnerId());
      var settled = trade.secondConfirmAndSettle(BOB_ID, confirmed.tradeId(), confirmed.version());
      check("COMMITTED".equals(settled.status()), "双端在线正常交易结算不受影响");
      check(
          scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=7704") == 1L,
          "正常成交后 Bob 收到装备");
    } finally {
      L076DisconnectCancelGuard.resetForTesting();
    }
  }

  private static L076DisconnectCancelGuard.CancelAction fastBusyAwareCancel(
      Path dbPath, TradeTransactionService trade) {
    return (database, characterId) -> {
      probeWriteLockImmediate(dbPath);
      return trade.cancelActiveTradeForCharacter(characterId);
    };
  }

  private static void probeWriteLockImmediate(Path dbPath) throws SQLException {
    try (Connection probe = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
        Statement st = probe.createStatement()) {
      st.execute("PRAGMA busy_timeout=1");
      st.execute("BEGIN IMMEDIATE");
      st.execute("ROLLBACK");
    }
  }

  private static Connection openWriteLock(Path dbPath) throws SQLException {
    Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbPath);
    try (Statement st = conn.createStatement()) {
      st.execute("BEGIN IMMEDIATE");
    }
    return conn;
  }

  private static void releaseWriteLock(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("ROLLBACK");
    }
  }

  private static boolean attemptGuardedSecondConfirm(
      TradeTransactionService trade, long actorId, TradeSession session) throws Exception {
    try {
      L076DisconnectCancelGuard.requireBothParticipantsOnline(
          session.initiatorId(), session.partnerId());
      trade.secondConfirmAndSettle(actorId, session.tradeId(), session.version());
      return false;
    } catch (IllegalStateException expected) {
      return expected.getMessage() != null && expected.getMessage().contains("L076");
    }
  }

  @FunctionalInterface
  private interface Condition {
    boolean test() throws Exception;
  }

  private static void awaitCondition(Condition condition, long timeoutMs) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      if (condition.test()) {
        return;
      }
      Thread.sleep(20L);
    }
    throw new AssertionError("Timed out waiting for compensation condition");
  }

  private static void initSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',5000,1000,60),(2,'Bob',5000,1000,60),(3,'Carol',5000,1000,60)");
      st.execute("INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,ItemLevel,Grade,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',60,'RARE',1)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long ownerId, int slot, long uid, int enhance)
      throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
              + "VALUES(" + ownerId + "," + (400 + slot) + "," + slot + "," + uid
              + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError("FAIL: " + label);
    }
    checks++;
  }
}
