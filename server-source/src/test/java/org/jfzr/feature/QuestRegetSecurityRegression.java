/* 【模块职责】在隔离临时 SQLite 上验证 0x32B1 全渠道持有量核算与接取周期锚定的定向安全回归。
 * 【上游入口与下游输出】经 P12ProgressionMiscService 派发 0x32B1，校验共享仓、同账号小号、邮件、托管、拍卖与跨日周期拦截及合法差额补发。
 * 【线程模型与不变量】单线程独占临时 SQLite 库并在结束时清理；拒绝路径零写入、零道具增长且推送 0x1860。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 python3 server-source/build.py 后编译并执行 org.jfzr.feature.QuestRegetSecurityRegression。
 */

package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;

public final class QuestRegetSecurityRegression {
  private static final int OP_REGET = P12ProgressionMiscService.OP_QUEST_REGET_ACCEPT_REWARD;
  private static final String ITEM = "Quest_Main_Relic";

  private final Database db;
  private final P12WaveStateDao dao;
  private int assertions;

  private QuestRegetSecurityRegression(Database db) throws Exception {
    this.db = db;
    db.applySchema();
    initFixtures(db);
    this.dao = new P12WaveStateDao(db, P12WaveRouter.batchEngineFor(db));
  }

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("quest-reget-sec-", ".db");
    try (Database database = new Database(dbFile.toString())) {
      QuestRegetSecurityRegression suite = new QuestRegetSecurityRegression(database);
      suite.runAll();
      P12WaveRouter.shutdownBatchEngine(database);
      System.out.println(
          "PASS QuestRegetSecurityRegression (" + suite.assertions + " assertions)");
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private void runAll() throws Exception {
    caseASharedBankAndAltBagBlocked();
    caseBMailEscrowAndAuctionBlocked();
    caseCCrossDayRepeatAndDailyAnchoredToAcceptCycle();
    caseDLegitimateDeficitAndSameCycleDuplicate();
  }

  private void caseASharedBankAndAltBagBlocked() throws Exception {
    Session mainChar = session(101);
    byte[] req = encodeWString("Q_MAIN_LOCKED");

    // 1. Store 2 items in shared account bank (category=1, owner_id=account 10)
    exec("INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count) "
        + "VALUES(10,1,0,0,10,'Quest_Main_Relic',2)");
    Map<String, Object> sharedBankRes = invokeReget(mainChar, req);
    assertRejected1860(sharedBankRes, "Case A1: shared bank blocks 0x32B1");
    check(bagCount(101) == 0, "Case A1: bag stays 0");
    check(regetCount(101, "Q_MAIN_LOCKED") == 0, "Case A1: no REGET_ACCEPT receipt written");
    exec("DELETE FROM p8_bank_item");

    // 2. Move 2 items to same-account alt character 102 bag
    exec("INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab) "
        + "VALUES(102,0,0,5001,0,'Quest_Main_Relic',10,'NORMAL',0,2,0,3)");
    Map<String, Object> altBagRes = invokeReget(mainChar, req);
    assertRejected1860(altBagRes, "Case A2: same-account alt bag blocks 0x32B1");
    check(bagCount(101) == 0, "Case A2: main bag stays 0");
    check(regetCount(101, "Q_MAIN_LOCKED") == 0, "Case A2: no REGET_ACCEPT receipt written");
    exec("DELETE FROM character_inventory WHERE character_id=102");
  }

  private void caseBMailEscrowAndAuctionBlocked() throws Exception {
    Session mainChar = session(101);
    byte[] req = encodeWString("Q_MAIN_LOCKED");

    // 1. Mail attachment HELD (received by account char 101)
    exec("INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(1,101,0,'t','m',1000,0,'',0,0,0)");
    exec("INSERT INTO mail_attachments(mail_id,item_uid,origin_uid,item_id,item_row_id,grade,"
        + "durability,stack_count,tab,origin_slot,state) "
        + "VALUES(1,6001,6001,'Quest_Main_Relic',10,'NORMAL',0,2,3,0,'HELD')");
    assertRejected1860(invokeReget(mainChar, req), "Case B1: HELD mail_attachments recipient blocks 0x32B1");
    check(bagCount(101) == 0, "Case B1: bag stays 0");

    // 2. Mail attachment HELD (sent by account char 101 to external char 201 via mail_currency_meta)
    exec("UPDATE track2_mail SET owner=201 WHERE id=1");
    exec("INSERT INTO mail_currency_meta(mail_id,sender_id,sender_name,dia,quartz,mail_kind) "
        + "VALUES(1,101,'Hero101',0,0,'PLAYER')");
    assertRejected1860(invokeReget(mainChar, req), "Case B2: HELD mail_attachments sender blocks 0x32B1");
    exec("DELETE FROM mail_attachments; DELETE FROM mail_currency_meta; DELETE FROM track2_mail");

    // 3. Unclaimed legacy track2_mail item
    exec("INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,claimed,deleted) "
        + "VALUES(2,102,0,'t','m',1000,0,'Quest_Main_Relic',2,0,0)");
    assertRejected1860(invokeReget(mainChar, req), "Case B3: unclaimed track2_mail blocks 0x32B1");
    exec("DELETE FROM track2_mail");

    // 4. Trade escrow HELD
    exec("INSERT INTO trade_sessions(trade_id,initiator_id,partner_id,target_name,status,created_at,updated_at) "
        + "VALUES('tr-1',101,201,'Other','OPEN',1000,1000)");
    exec("INSERT INTO trade_escrow_items(trade_id,owner_id,item_uid,origin_uid,item_id,item_row_id,"
        + "grade,durability,stack_count,tab,origin_slot,state) "
        + "VALUES('tr-1',101,7001,7001,'Quest_Main_Relic',10,'NORMAL',0,2,3,0,'HELD')");
    assertRejected1860(invokeReget(mainChar, req), "Case B4: trade_escrow_items HELD blocks 0x32B1");
    check(bagCount(101) == 0, "Case B4: bag stays 0");
    exec("DELETE FROM trade_escrow_items; DELETE FROM trade_sessions");

    // 5. Active auction listing
    exec("INSERT INTO auction_listings(seller_id,item_uid,origin_uid,item_id,item_row_id,category,"
        + "grade,durability,stack_count,tab,origin_slot,buyout_price,created_at,expires_at,status) "
        + "VALUES(101,8001,8001,'Quest_Main_Relic',10,'MAT','NORMAL',0,2,3,0,100,1000,9999999999,'ACTIVE')");
    assertRejected1860(invokeReget(mainChar, req), "Case B5: auction_listings ACTIVE blocks 0x32B1");
    check(bagCount(101) == 0, "Case B5: bag stays 0");
    exec("DELETE FROM auction_listings");
  }

  private void caseCCrossDayRepeatAndDailyAnchoredToAcceptCycle() throws Exception {
    Session hero = session(101);
    String yesterday = DailyGrants.businessDay().minusDays(1).toString();
    String today = DailyGrants.businessDay().toString();

    // REPEAT quest: active with cycle '0', REGET_ACCEPT already used -> blocked on next day
    exec("INSERT INTO character_quest(character_id,quest_id,state) VALUES(101,'Q_REPEAT_1','ACCEPTED')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_REPEAT_1','ACCEPT','0','')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_REPEAT_1','REGET_ACCEPT','0','')");
    assertRejected1860(
        invokeReget(hero, encodeWString("Q_REPEAT_1")),
        "Case C1: active REPEAT quest blocked across day");
    check(regetCount(101, "Q_REPEAT_1") == 1, "Case C1: REPEAT REGET_ACCEPT count unchanged");
    check(bagCount(101) == 0, "Case C1: REPEAT grants 0 items");

    // Complete cycle '0' and re-accept cycle '1' -> allowed once in new cycle
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_REPEAT_1','COMPLETE','0','')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_REPEAT_1','ACCEPT','1','')");
    Map<String, Object> newRepeatOk = invokeReget(hero, encodeWString("Q_REPEAT_1"));
    check(intVal(newRepeatOk, "Result") == 0, "Case C2: REPEAT new cycle reget succeeds");
    check(bagCount(101) == 2, "Case C2: REPEAT new cycle granted 2 items");
    check(regetCount(101, "Q_REPEAT_1") == 2, "Case C2: REPEAT recorded cycle '1' receipt");
    exec("DELETE FROM character_inventory WHERE character_id=101");

    // DAILY quest: accepted yesterday (cycle=yesterday) and reget used yesterday -> blocked today
    exec("INSERT INTO character_quest(character_id,quest_id,state) VALUES(101,'Q_DAILY_1','ACCEPTED')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_DAILY_1','ACCEPT','" + yesterday + "','')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_DAILY_1','REGET_ACCEPT','" + yesterday + "','')");
    assertRejected1860(
        invokeReget(hero, encodeWString("Q_DAILY_1")),
        "Case C3: active DAILY quest accepted yesterday blocked today");
    check(regetCount(101, "Q_DAILY_1") == 1, "Case C3: DAILY REGET_ACCEPT count unchanged");
    check(bagCount(101) == 0, "Case C3: DAILY grants 0 items");

    // Complete yesterday's DAILY and accept today's DAILY -> allowed once today
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_DAILY_1','COMPLETE','" + yesterday + "','')");
    exec("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_DAILY_1','ACCEPT','" + today + "','')");
    Map<String, Object> newDailyOk = invokeReget(hero, encodeWString("Q_DAILY_1"));
    check(intVal(newDailyOk, "Result") == 0, "Case C4: DAILY new cycle reget succeeds");
    check(bagCount(101) == 2, "Case C4: DAILY new cycle granted 2 items");
    check(regetCount(101, "Q_DAILY_1") == 2, "Case C4: DAILY recorded today receipt");
    exec("DELETE FROM character_inventory WHERE character_id=101");
  }

  private void caseDLegitimateDeficitAndSameCycleDuplicate() throws Exception {
    Session hero = session(101);
    byte[] req = encodeWString("Q_MAIN_LOCKED");

    // Account holds 1/2 in shared bank -> legitimate deficit of 1 granted once
    exec("INSERT INTO p8_bank_item(owner_id,category,page,slot,item_row_id,item_id,stack_count) "
        + "VALUES(10,1,0,0,10,'Quest_Main_Relic',1)");
    Map<String, Object> ok = invokeReget(hero, req);
    check(intVal(ok, "Result") == 0, "Case D1: partial deficit 0x32B1 succeeds");
    check(ok.get(P12StockSaveBridge.STOCK_ITEMS_SYNC_KEY) instanceof List<?> list && !list.isEmpty(),
        "Case D1: emits STOCK_ITEMS_SYNC_KEY");
    check(bagCount(101) == 1, "Case D1: granted exact deficit of 1 (total account = 2)");
    check(regetCount(101, "Q_MAIN_LOCKED") == 1, "Case D1: recorded 1 REGET_ACCEPT receipt");

    // Clear all items and retry in same cycle -> still blocked by REGET_ACCEPT receipt
    exec("DELETE FROM p8_bank_item; DELETE FROM character_inventory WHERE character_id=101");
    assertRejected1860(
        invokeReget(hero, req),
        "Case D2: second 0x32B1 in same cycle rejected even at 0 held");
    check(bagCount(101) == 0, "Case D2: second request grants 0 items");
  }

  private Map<String, Object> invokeReget(Session s, byte[] body) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    overrides.put("Result", 0);
    P12ProgressionMiscService.handleWave4(
        dao, s.characterId(), s, "QuestSystem", new Packet(OP_REGET, body), overrides);
    return overrides;
  }

  private void assertRejected1860(Map<String, Object> res, String msg) {
    check(intVal(res, "Result") == 1, msg + " (Result=1)");
    Object raw = res.get(QuestWave4AuxiliaryService.FAILURE_PUSH_PACKET_KEY);
    check(raw instanceof Packet, msg + " (push present)");
    Packet push = (Packet) raw;
    check(push.opcode() == P12ProgressionMiscService.S2C_QUEST_REGET_ACCEPT_REWARD_FAILED,
        msg + " (opcode 0x1860)");
    check(P12BinaryWireCodec.decodeS2c(push.opcode(), push.body()) != null, msg + " (decodable)");
  }

  private long bagCount(int charId) throws Exception {
    return count("SELECT COALESCE(SUM(stack_count),0) FROM character_inventory "
        + "WHERE character_id=" + charId + " AND item_id='" + ITEM + "'");
  }

  private long regetCount(int charId, String questId) throws Exception {
    return count("SELECT COUNT(*) FROM character_quest_reward_event "
        + "WHERE character_id=" + charId + " AND quest_id='" + questId + "' AND event='REGET_ACCEPT'");
  }

  private long count(String sql) throws Exception {
    try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private void exec(String sql) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      for (String part : sql.split(";")) {
        if (!part.isBlank()) {
          st.execute(part.trim());
        }
      }
    }
  }

  private static Session session(int charId) {
    Session s = new Session("q-sec-" + charId, null, null);
    s.characterId(charId);
    s.accountId(10);
    s.account("acc10");
    s.playerSerial(1000 + charId);
    return s;
  }

  private static byte[] encodeWString(String text) {
    PacketWriter w = new PacketWriter();
    w.u16(text.length() + 1);
    w.bytes(text.getBytes(StandardCharsets.UTF_16LE));
    w.u16(0);
    return w.toByteArray();
  }

  private static int intVal(Map<String, Object> map, String key) {
    return ((Number) map.get(key)).intValue();
  }

  private void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void initFixtures(Database db) throws Exception {
    try (Connection c = db.open(); Statement st = c.createStatement()) {
      createSchemaTables(st);
      seedAccountsAndQuests(st);
    }
  }

  private static void createSchemaTables(Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion(character_id INT, paid_expand_level INT)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INT, slot_key INT, slot_index INT, "
        + "item_serial INT, item_serial_hi INT, item_id TEXT, item_row_id INT, grade TEXT, "
        + "durability REAL, stack_count INT, equipped INT, tab INT, enhance_level INT DEFAULT 0, "
        + "option_choice TEXT, UNIQUE(character_id, tab, slot_index))");
    st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
        + "ExpandLevel INT, SlotSize INT, CashInventoryNumber INT, src_file TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, MaxStackCount INT, "
        + "MaxPossessionLimit INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
        + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
        + "EquipInfo_InitialEnhanceLevel TEXT, EnhanceInfo_InitialEnhanceLevel TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS quest_rule_definition("
        + "quest_id TEXT PRIMARY KEY, category TEXT NOT NULL, level INTEGER NOT NULL, "
        + "definition_xml TEXT NOT NULL, source TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_reward_event("
        + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL, event TEXT NOT NULL, "
        + "cycle TEXT NOT NULL, selected_item TEXT NOT NULL DEFAULT '', "
        + "PRIMARY KEY(character_id, quest_id, event, cycle))");
    st.execute("CREATE TABLE IF NOT EXISTS p8_bank_item("
        + "owner_id INTEGER NOT NULL, category INTEGER NOT NULL, page INTEGER NOT NULL, "
        + "slot INTEGER NOT NULL, item_row_id INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "stack_count INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS track2_mail("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL, "
        + "title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, "
        + "gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '', "
        + "quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0, "
        + "claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS mail_currency_meta("
        + "mail_id INTEGER PRIMARY KEY, sender_id INTEGER NOT NULL DEFAULT 0, "
        + "sender_name TEXT NOT NULL DEFAULT '', dia INTEGER NOT NULL DEFAULT 0, "
        + "quartz INTEGER NOT NULL DEFAULT 0, mail_kind TEXT NOT NULL DEFAULT 'SYSTEM', claimed_at INTEGER)");
    st.execute("CREATE TABLE IF NOT EXISTS mail_attachments("
        + "attach_id INTEGER PRIMARY KEY AUTOINCREMENT, mail_id INTEGER NOT NULL, "
        + "item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL, "
        + "stack_count INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, "
        + "option_choice TEXT, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL, state TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS trade_sessions("
        + "trade_id TEXT PRIMARY KEY, initiator_id INTEGER NOT NULL, partner_id INTEGER NOT NULL DEFAULT 0, "
        + "target_name TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS trade_escrow_items("
        + "escrow_id INTEGER PRIMARY KEY AUTOINCREMENT, trade_id TEXT NOT NULL, owner_id INTEGER NOT NULL, "
        + "item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "item_row_id INTEGER NOT NULL, grade TEXT NOT NULL, durability REAL NOT NULL, "
        + "stack_count INTEGER NOT NULL, enhance_level INTEGER NOT NULL DEFAULT 0, "
        + "option_choice TEXT, tab INTEGER NOT NULL, origin_slot INTEGER NOT NULL, state TEXT NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS auction_listings("
        + "listing_id INTEGER PRIMARY KEY AUTOINCREMENT, seller_id INTEGER NOT NULL, "
        + "item_uid INTEGER NOT NULL, origin_uid INTEGER NOT NULL, item_id TEXT NOT NULL, "
        + "item_row_id INTEGER NOT NULL, category TEXT NOT NULL, grade TEXT NOT NULL, "
        + "durability REAL NOT NULL, stack_count INTEGER NOT NULL, tab INTEGER NOT NULL, "
        + "origin_slot INTEGER NOT NULL, buyout_price INTEGER NOT NULL, "
        + "created_at INTEGER NOT NULL, expires_at INTEGER NOT NULL, status TEXT NOT NULL)");
  }

  private static void seedAccountsAndQuests(Statement st) throws Exception {
    st.execute("INSERT INTO inventory_tab_map VALUES('MATERIAL_TAB',3,'ROLE')");
    st.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
    st.execute("INSERT INTO ItemInfo VALUES("
        + "10,'Quest_Main_Relic','MATERIAL_TAB',99,99,'NORMAL',0,'','1','','','')");
    st.execute("INSERT INTO account(id,login,cash_point) VALUES(10,'acc10',0),(20,'acc20',0)");
    st.execute("INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
        + "(101,10,0,'Hero101',1,50,1000),(102,10,1,'Alt102',1,50,1000),(201,20,0,'Other201',1,50,1000)");
    String itemsXml = "<AcceptReward><ItemsToGive>"
        + "<Element type=\"pair\"><key value=\"Quest_Main_Relic\"/><value value=\"2\"/></Element>"
        + "</ItemsToGive></AcceptReward>";
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_MAIN_LOCKED','MAIN',10,"
        + "'<Quest CannotGiveUp=\"true\">" + itemsXml + "</Quest>','test')");
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_REPEAT_1','REPEAT',10,"
        + "'<Quest RepeatCount=\"1\">" + itemsXml + "</Quest>','test')");
    st.execute("INSERT INTO quest_rule_definition VALUES('Q_DAILY_1','DAILY',10,"
        + "'<Quest>" + itemsXml + "</Quest>','test')");
    st.execute("INSERT INTO character_quest(character_id,quest_id,state) VALUES(101,'Q_MAIN_LOCKED','ACCEPTED')");
    st.execute("INSERT INTO character_quest_reward_event(character_id,quest_id,event,cycle,selected_item) "
        + "VALUES(101,'Q_MAIN_LOCKED','ACCEPT','once','')");
  }
}
