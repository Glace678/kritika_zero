// 【模块职责】验证 TradeSettlements.handleFirstConfirm 先算快照哈希再落盘 LOCKED 的顺序不变量。
// 【上游入口与下游输出】经由 P12SocialService.handleWave3 驱动首确认、持久化与二确认闭环。
// 【线程模型与不变量】哈希失败或写盘失败时内存与 p12_trade_escrow 均保持原状态，杜绝幽灵 LOCKED。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 TradeSettlements 首确认逻辑后运行本测试与 build.py。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class TradeFirstConfirmHashOrderRegression {
  private static int checks = 0;

  private TradeFirstConfirmHashOrderRegression() {}

  public static void main(String[] args) throws Exception {
    testProbe4MissingEscrowedItemDoesNotDirtyDbLocked();
    testPersistEscrowFailureKeepsMemoryAndDbConsistent();
    testValidFirstConfirmLocksAndSecondConfirmCommits();
    System.out.println("PASS TradeFirstConfirmHashOrderRegression checks=" + checks);
  }

  private static void testProbe4MissingEscrowedItemDoesNotDirtyDbLocked() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-probe4-hash-first-");
    try (Database db = new Database(dir.resolve("probe4.db").toString(), SoloBalance.VANILLA)) {
      try {
        var dao = setupEscrowTrade(db);
        Session alice = makeSession(1, "Alice");
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int versionBefore = TradeEscrowBook.currentVersion(tradeId);
        backdateOfferUpdatedMs(tradeId, 4000L);

        // PROBE 4: 首确认前移除 Alice 的托管物品，迫使 computeSnapshotHashForLock 失败返回 null。
        exec(db, "DELETE FROM character_inventory WHERE character_id=1 AND item_serial=1001");

        Map<String, Object> res = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(versionBefore));
        check(!Integer.valueOf(0).equals(res.get("Result")) && res.get("Result") != null,
            "PROBE 4: 托管物品缺失时首确认必须返回非 0 失败码: " + res);
        check(res.get("Confirmer") == null, "PROBE 4: 失败时不应设置 Confirmer");
        check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "PROBE 4: 内存状态应保持 ESCROW");
        check("ESCROW".equals(dao.loadTradeEscrowState(tradeId)),
            "PROBE 4: 数据库 p12_trade_escrow.state 应保持 ESCROW 而非脏写 LOCKED");
        check(TradeEscrowBook.LOCKED_SNAPSHOT_HASH.get(tradeId) == null,
            "PROBE 4: 失败时不得写入 LOCKED_SNAPSHOT_HASH");
        check(TradeEscrowBook.FIRST_APPROVER.get(tradeId) == null,
            "PROBE 4: 失败时不得写入 FIRST_APPROVER");
        check(TradeEscrowBook.currentVersion(tradeId) == versionBefore,
            "PROBE 4: 失败时不得递增交易版本号");

        dispatch(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testPersistEscrowFailureKeepsMemoryAndDbConsistent() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-lock-persist-fail-");
    try (Database db = new Database(dir.resolve("persist-fail.db").toString(), SoloBalance.VANILLA)) {
      try {
        var dao = setupEscrowTrade(db);
        Session alice = makeSession(1, "Alice");
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int versionBefore = TradeEscrowBook.currentVersion(tradeId);
        backdateOfferUpdatedMs(tradeId, 4000L);

        exec(db, "CREATE TRIGGER test_block_lock_persist BEFORE UPDATE ON p12_trade_escrow "
            + "WHEN NEW.state='LOCKED' "
            + "BEGIN SELECT RAISE(ABORT, 'simulated lock persist failure'); END");

        Map<String, Object> failedRes = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(versionBefore));
        check(Integer.valueOf(1).equals(failedRes.get("Result")),
            "落盘 LOCKED 异常时必须捕获并返回失败码 1: " + failedRes);
        check(failedRes.get("Confirmer") == null, "落盘异常时不应设置 Confirmer");
        check("ESCROW".equals(P12SocialService.currentTrade(1).status()),
            "落盘异常时内存状态必须保持 ESCROW");
        check("ESCROW".equals(dao.loadTradeEscrowState(tradeId)),
            "落盘异常时数据库状态必须保持 ESCROW");
        check(TradeEscrowBook.LOCKED_SNAPSHOT_HASH.get(tradeId) == null,
            "落盘异常时不得写入 LOCKED_SNAPSHOT_HASH");
        check(TradeEscrowBook.FIRST_APPROVER.get(tradeId) == null,
            "落盘异常时不得写入 FIRST_APPROVER");
        check(TradeEscrowBook.currentVersion(tradeId) == versionBefore,
            "落盘异常时不得递增版本号");

        exec(db, "DROP TRIGGER test_block_lock_persist");
        Map<String, Object> retryRes = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(versionBefore));
        check("Alice".equals(retryRes.get("Confirmer")), "恢复写盘后同一版本号重试首确认应成功");
        check("LOCKED".equals(P12SocialService.currentTrade(1).status()), "重试后内存推进至 LOCKED");
        check("LOCKED".equals(dao.loadTradeEscrowState(tradeId)), "重试后数据库推进至 LOCKED");

        dispatch(dao, alice, P12SocialService.OP_TRADE_CANCEL, new byte[0]);
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static void testValidFirstConfirmLocksAndSecondConfirmCommits() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-lock-valid-commit-");
    try (Database db = new Database(dir.resolve("valid.db").toString(), SoloBalance.VANILLA)) {
      try {
        var dao = setupEscrowTrade(db);
        Session alice = makeSession(1, "Alice");
        Session bob = makeSession(2, "Bob");
        String tradeId = P12SocialService.currentTrade(1).tradeId();
        int versionBefore = TradeEscrowBook.currentVersion(tradeId);
        backdateOfferUpdatedMs(tradeId, 4000L);

        Map<String, Object> firstRes = dispatch(
            dao, alice, P12SocialService.OP_TRADE_FIRST_CONFIRM, u32s(versionBefore));
        check("Alice".equals(firstRes.get("Confirmer")), "合法首确认应返回 Confirmer=Alice");
        check("LOCKED".equals(P12SocialService.currentTrade(1).status()), "合法首确认后内存态为 LOCKED");
        check("LOCKED".equals(dao.loadTradeEscrowState(tradeId)), "合法首确认后库内态为 LOCKED");
        check(Integer.valueOf(1).equals(TradeEscrowBook.FIRST_APPROVER.get(tradeId)),
            "合法首确认后 FIRST_APPROVER 完整落位");
        String lockedHash = TradeEscrowBook.LOCKED_SNAPSHOT_HASH.get(tradeId);
        check(lockedHash != null && lockedHash.length() == 64,
            "合法首确认后 LOCKED_SNAPSHOT_HASH 非空且为 64 位摘要");
        int versionAfterFirst = TradeEscrowBook.currentVersion(tradeId);
        check(versionAfterFirst == versionBefore + 1, "合法首确认后版本号递增 1");

        Map<String, Object> secondRes = dispatch(
            dao, bob, P12SocialService.OP_TRADE_SECOND_CONFIRM, u32s(versionAfterFirst));
        check(Integer.valueOf(0).equals(secondRes.get("Result")), "二确认应正常原子成交");
        check("COMMITTED".equals(dao.loadTradeEscrowState(tradeId)), "二确认后库内态为 COMMITTED");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=1001") == 2L,
            "Alice 物品 1001 已移交 Bob");
        check(scalar(db, "SELECT character_id FROM character_inventory WHERE item_serial=2001") == 1L,
            "Bob 物品 2001 已移交 Alice");
        check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 9700L
            && scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10300L,
            "双方金币精确守恒");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    }
  }

  private static P12WaveStateDao setupEscrowTrade(Database db) throws Exception {
    exec(db, "CREATE TABLE game_character ("
        + "id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, "
        + "level INTEGER DEFAULT 60, updated_at TEXT)");
    exec(db, "CREATE TABLE ItemInfo ("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, "
        + "MarketCategory TEXT, ItemLevel INTEGER DEFAULT 60, Grade TEXT DEFAULT 'RARE', "
        + "MaxStackCount INTEGER DEFAULT 1)");
    exec(db, "CREATE TABLE character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL, "
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
        + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0, "
        + "item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, "
        + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, "
        + "stack_count INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, "
        + "enhance_level INTEGER DEFAULT 0, option_choice TEXT DEFAULT '', "
        + "is_bound INTEGER DEFAULT 0, expire_time TEXT, tab INTEGER DEFAULT 0)");
    exec(db, "INSERT INTO game_character(id,name,gold,dia,level) VALUES "
        + "(1,'Alice',10000,1000,60),(2,'Bob',10000,1000,60)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,MaxStackCount) "
        + "VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','010101',1),"
        + "(12,'Equip_Armor_01','NONE','EQUIPMENT_TAB','010201',1)");
    exec(db, "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,enhance_level,"
        + "option_choice,is_bound,tab) VALUES "
        + "(1,1,1,0,1001,0,'Equip_Blade_01',10,'RARE',100.0,1,0,7,'ATK+10',0,0),"
        + "(2,2,1,0,2001,0,'Equip_Armor_01',12,'RARE',95.0,1,0,5,'DEF+8',0,0)");

    var dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
    Session alice = makeSession(1, "Alice");
    Session bob = makeSession(2, "Bob");
    dispatch(dao, alice, P12SocialService.OP_TRADE_BEGIN, RoleListBuilder.wstr("Bob"));
    dispatch(dao, bob, P12SocialService.OP_TRADE_ANSWER, u32s(0));
    dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
    dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_ITEM, u32s(0, 0, 0, 1));
    dispatch(dao, alice, P12SocialService.OP_TRADE_PUT_GOLD, u32s(400, 0));
    dispatch(dao, bob, P12SocialService.OP_TRADE_PUT_GOLD, u32s(100, 0));
    return dao;
  }

  private static Session makeSession(int charId, String name) {
    Session session = new Session("probe4-" + charId, null, null);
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

  private static void backdateOfferUpdatedMs(String tradeId, long deltaMs) {
    TradeEscrowBook.OFFER_UPDATED_MS.put(tradeId, System.currentTimeMillis() - deltaMs);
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
