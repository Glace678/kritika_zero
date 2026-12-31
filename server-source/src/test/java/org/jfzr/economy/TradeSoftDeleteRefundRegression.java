// 【模块职责】定向回归验证交易退邮软删放行与删角托管守卫的双层闭环（含满包 60 格、满钱包与负向对照）。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上验证 TradeSettlement、MailService、EscrowGuard、CharacterDao 与 CharacterLifecycle。
// 【线程模型与不变量】覆盖 disconnect/cancel/expire/recover 四条退回路径与跨角色资产守恒，不碰真实存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改交易退邮类型、托管守卫或删角流程后运行本类与 PhaseDEconomyRegression。

package org.jfzr.economy;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.P12SocialService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TradeSoftDeleteRefundRegression {
  private static final int OP_DELETE_REPLY = 43570;
  private static final String[] FOUR_PATHS = {"disconnect", "cancel", "expire", "recover"};
  private static int checks;

  private TradeSoftDeleteRefundRegression() {}

  public static void main(String[] args) throws Exception {
    runAll();
    System.out.println("PASS TradeSoftDeleteRefundRegression checks=" + checks);
  }

  public static void runAll() throws Exception {
    testScenarioASoftDeleteGuardDuringOpenTradeAndMail();
    for (String path : FOUR_PATHS) {
      testScenarioBSoftDeletedFullBag60Slots(path);
      testScenarioCSoftDeletedFullWalletConservation(path);
    }
    testScenarioDSystemMailRejectsSoftDeletedWhileEscrowKindAllows();
  }

  private static void testScenarioASoftDeleteGuardDuringOpenTradeAndMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-trade-softdel-a-");
    Path dbPath = dir.resolve("scenario-a.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.db.path", dbPath.toString());
    System.setProperty("jfzr.resource.root", Path.of("resource-minimal").toAbsolutePath().toString());
    try (GameContext ctx = openMinimalContext(ServerConfig.load())) {
      Database db = ctx.database();
      initTradeAndMailTables(db);
      verifyDeleteBlockedDuringOpenTrade(ctx, new GameHandler(ctx), db);
      verifyUnclaimedMailBlocksDeleteCleanly(db, ctx.characters());
    } finally {
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      cleanupDbFiles(dir, dbPath);
    }
  }

  private static void verifyDeleteBlockedDuringOpenTrade(
      GameContext ctx, GameHandler game, Database db) throws Exception {
    CharacterDao dao = ctx.characters();
    long accA = ctx.accounts().findOrCreate("trade_guard_alice", "").id();
    long accB = ctx.accounts().findOrCreate("trade_guard_bob", "").id();
    CharacterDao.Character alice = dao.create(accA, 0, "TradeAlice", 1);
    CharacterDao.Character bob = dao.create(accB, 0, "TradeBob", 1);
    exec(db, "UPDATE game_character SET gold=5000, dia=500 WHERE id IN (" + alice.id() + "," + bob.id() + ")");
    seedEquip(db, alice.id(), 0, 91001L, 7);
    seedEquip(db, bob.id(), 0, 91002L, 5);

    var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
    var session = trade.beginOpenTrade(alice.id(), bob.id(), "TradeBob");
    String tradeId = session.tradeId();
    trade.putItem(alice.id(), tradeId, 0, 0, 1, 91001L);
    trade.putCurrency(alice.id(), tradeId, "GOLD", 1000L);
    trade.putItem(bob.id(), tradeId, 0, 0, 1, 91002L);
    trade.putCurrency(bob.id(), tradeId, "GOLD", 800L);

    check(!dao.markDeleted("trade_guard_alice", "TradeAlice"),
        "Scenario A: markDeleted rejects Alice during OPEN trade");
    check(!dao.markDeletedById(alice.id()),
        "Scenario A: markDeletedById rejects Alice during OPEN trade");
    invokeDeletePlayerAndVerifyNg(ctx, game, accA, alice);
    check(scalar(db, "SELECT count(*) FROM game_character WHERE id=" + alice.id() + " AND delete_at IS NULL") == 1L,
        "Scenario A: Alice delete_at stays NULL");
    check("OPEN".equals(queryString(db, "SELECT status FROM trade_sessions WHERE trade_id='" + tradeId + "'")),
        "Scenario A: trade session stays OPEN");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 2L,
        "Scenario A: both escrowed items stay HELD");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 2L,
        "Scenario A: both escrowed currencies stay HELD");
    trade.cancelTrade(bob.id(), tradeId);
  }

  private static void invokeDeletePlayerAndVerifyNg(
      GameContext ctx, GameHandler game, long accA, CharacterDao.Character alice) throws Exception {
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Session client = new Session("trade-guard-session", channel, Stage.GAME);
      client.account("trade_guard_alice");
      client.accountId((int) accA);
      client.characterId((int) alice.id());
      ctx.sessions().add(client);
      ctx.sessions().claimAccountOwnership(client);

      Class<?> lifecycle = Class.forName("org.jfzr.handler.CharacterLifecycle");
      Method onDelete = lifecycle.getDeclaredMethod(
          "onDeletePlayer", GameHandler.class, Session.class, Packet.class);
      onDelete.setAccessible(true);
      onDelete.invoke(null, game, client, new Packet(0, wstrPacket("TradeAlice")));

      List<Packet> replies = drainPackets(channel);
      check(replies.size() == 1 && hasDeleteReplyCode(replies, 1),
          "Scenario A: onDeletePlayer replies NG (result=1) without role list push");
      check(client.characterId() == alice.id(),
          "Scenario A: rejected onDeletePlayer keeps Alice session bound");
    } finally {
      channel.finishAndReleaseAll();
    }
  }

  private static void verifyUnclaimedMailBlocksDeleteCleanly(Database db, CharacterDao dao)
      throws Exception {
    var mail = new MailService(db);
    long bobId = scalar(db, "SELECT id FROM game_character WHERE name='TradeBob'");
    long aliceId = scalar(db, "SELECT id FROM game_character WHERE name='TradeAlice'");
    mail.sendMail(bobId, "TradeAlice", "UnclaimedGold", "1g", 1L, 0L, 0L, List.of());
    try (Connection conn = db.open()) {
      List<String> sources = EscrowGuard.listActiveEscrowSources(conn, aliceId);
      check(sources.contains("track2_mail"),
          "Scenario A: EscrowGuard lists track2_mail without UnsupportedOperationException");
    }
    check(!dao.markDeleted("trade_guard_alice", "TradeAlice"),
        "Scenario A: markDeleted cleanly rejects character with unclaimed asset mail");
  }

  private static void testScenarioBSoftDeletedFullBag60Slots(String path) throws Exception {
    String label = "ScenarioB-fullbag60-" + path;
    Path dir = Files.createTempDirectory("jfzr-softdel-bag60-" + path + "-");
    try (Database db = new Database(dir.resolve("bag60.db").toString(), SoloBalance.VANILLA)) {
      initLiteSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      var mail = new MailService(db);
      mail.listDetailed(1L);

      seedEquip(db, 1L, 0, 51001L, 9);
      seedEquip(db, 2L, 0, 52001L, 4);
      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putItem(1L, tradeId, 0, 0, 1, 51001L);
      trade.putCurrency(1L, tradeId, "GOLD", 1200L);
      trade.putItem(2L, tradeId, 0, 0, 1, 52001L);
      trade.putCurrency(2L, tradeId, "GOLD", 1500L);

      fillEquipBag(db, 1L, 60, 80000L);
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00' WHERE id=1");

      triggerRefundPath(db, trade, tradeId, path, 2L);
      verifyFullBagOutcome(db, trade, tradeId, label);
    }
  }

  private static void verifyFullBagOutcome(
      Database db, TradeTransactionService trade, String tradeId, String label) throws Exception {
    check("ROLLED_BACK".equals(trade.getSession(tradeId).status()), label + ": status ROLLED_BACK");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_items WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        label + ": zero HELD trade_escrow_items");
    check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
        label + ": zero HELD trade_escrow_currency");
    check(scalar(db, "SELECT count(*) FROM track2_mail m JOIN mail_currency_meta cm ON cm.mail_id=m.id "
        + "JOIN mail_attachments ma ON ma.mail_id=m.id WHERE m.owner=1 AND m.claimed=0 "
        + "AND cm.mail_kind='TRADE' AND ma.state='HELD' AND ma.item_uid=51001 AND ma.enhance_level=9") == 1L,
        label + ": Alice received TRADE refund mail with HELD attachment");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=2") == 10000L,
        label + ": Bob gold fully restored");
    check(scalar(db, "SELECT count(*) FROM character_inventory WHERE character_id=2 AND item_serial=52001") == 1L,
        label + ": Bob equipment restored to inventory");
    var next = trade.beginOpenTrade(2L, 3L, "Carol");
    check("OPEN".equals(next.status()), label + ": Bob can immediately open new trade");
    trade.cancelTrade(2L, next.tradeId());
  }

  private static void testScenarioCSoftDeletedFullWalletConservation(String path) throws Exception {
    String label = "ScenarioC-fullwallet-" + path;
    Path dir = Files.createTempDirectory("jfzr-softdel-wallet-" + path + "-");
    try (Database db = new Database(dir.resolve("wallet.db").toString(), SoloBalance.VANILLA)) {
      initLiteSchema(db);
      var trade = new TradeTransactionService(db, Clock.systemUTC(), 0L);
      new MailService(db).listDetailed(1L);

      var session = trade.beginOpenTrade(1L, 2L, "Bob");
      String tradeId = session.tradeId();
      trade.putCurrency(1L, tradeId, "GOLD", 2000L);
      trade.putCurrency(1L, tradeId, "DIA", 300L);
      trade.putCurrency(2L, tradeId, "GOLD", 4000L);
      trade.putCurrency(2L, tradeId, "DIA", 250L);

      exec(db, "UPDATE game_character SET gold=" + Integer.MAX_VALUE
          + ", dia=" + Integer.MAX_VALUE + ", delete_at='2026-12-30T00:00:00' WHERE id=1");
      long expectedGold = (long) Integer.MAX_VALUE + 2000L + 10000L;
      long expectedDia = (long) Integer.MAX_VALUE + 300L + 1000L;

      triggerRefundPath(db, trade, tradeId, path, 2L);

      check("ROLLED_BACK".equals(trade.getSession(tradeId).status()), label + ": status ROLLED_BACK");
      check(scalar(db, "SELECT count(*) FROM trade_escrow_currency WHERE trade_id='" + tradeId + "' AND state='HELD'") == 0L,
          label + ": zero HELD trade_escrow_currency");
      long aliceMailGold = scalar(db, "SELECT COALESCE(SUM(m.gold),0) FROM track2_mail m "
          + "JOIN mail_currency_meta cm ON cm.mail_id=m.id "
          + "WHERE m.owner=1 AND m.claimed=0 AND m.deleted=0 AND cm.mail_kind='TRADE'");
      long aliceMailDia = scalar(db, "SELECT COALESCE(SUM(cm.dia),0) FROM track2_mail m "
          + "JOIN mail_currency_meta cm ON cm.mail_id=m.id "
          + "WHERE m.owner=1 AND m.claimed=0 AND m.deleted=0 AND cm.mail_kind='TRADE'");
      check(aliceMailGold == 2000L && aliceMailDia == 300L,
          label + ": Alice received TRADE refund mail for both gold and dia");
      long actualGold = scalar(db, "SELECT gold FROM game_character WHERE id=1")
          + aliceMailGold + scalar(db, "SELECT gold FROM game_character WHERE id=2");
      long actualDia = scalar(db, "SELECT dia FROM game_character WHERE id=1")
          + aliceMailDia + scalar(db, "SELECT dia FROM game_character WHERE id=2");
      check(actualGold == expectedGold && actualDia == expectedDia,
          label + ": cross-character gold & dia strictly conserved");
    }
  }

  private static void testScenarioDSystemMailRejectsSoftDeletedWhileEscrowKindAllows()
      throws Exception {
    Path dir = Files.createTempDirectory("jfzr-softdel-neg-");
    try (Database db = new Database(dir.resolve("neg.db").toString(), SoloBalance.VANILLA)) {
      initLiteSchema(db);
      new MailService(db).listDetailed(1L);
      exec(db, "UPDATE game_character SET delete_at='2026-12-30T00:00:00' WHERE id=1");

      boolean rejected = false;
      try (Connection conn = db.open()) {
        MailService.deliverCurrencyMail(conn, 1L, "neg-system-softdel", "普通系统邮件", "测试",
            100, 0L, 0L, MailService.DEFAULT_SENDER, "SYSTEM");
      } catch (IllegalArgumentException expected) {
        rejected = "System mail recipient is not active".equals(expected.getMessage());
      }
      check(rejected, "Scenario D: ordinary SYSTEM mail still rejects soft-deleted recipient");

      try (Connection conn = db.open()) {
        long tradeMailId = MailService.deliverCurrencyMail(conn, 1L, "neg-trade-softdel", "交易退回",
            "测试", 50, 0L, 0L, MailService.DEFAULT_SENDER, "TRADE");
        long refundMailId = MailService.deliverCurrencyMail(conn, 1L, "neg-traderefund-softdel",
            "交易退回2", "测试", 60, 0L, 0L, MailService.DEFAULT_SENDER, "TRADE_REFUND");
        check(tradeMailId > 0L && refundMailId > 0L,
            "Scenario D: TRADE and TRADE_REFUND escrow mails deliver to soft-deleted recipient");
      }
    }
  }

  private static void triggerRefundPath(
      Database db, TradeTransactionService trade, String tradeId, String path, long actorId)
      throws Exception {
    if ("disconnect".equals(path)) {
      P12SocialService.onCharacterDisconnect(db, actorId);
      return;
    }
    if ("cancel".equals(path)) {
      trade.cancelTrade(actorId, tradeId);
      return;
    }
    if ("expire".equals(path)) {
      exec(db, "UPDATE trade_sessions SET updated_at=100 WHERE trade_id='" + tradeId + "'");
      var report = TradeTransactionService.expireStaleSessions(db, 1000L, 60L, 60L);
      check(report.sessionsRolledBack() == 1, path + ": expireStaleSessions rolled back 1");
      return;
    }
    var report = TradeTransactionService.recoverPendingEscrows(db);
    check(report.sessionsRolledBack() == 1, path + ": recoverPendingEscrows rolled back 1");
  }

  private static GameContext openMinimalContext(ServerConfig config) throws Exception {
    Database database = new Database(config.databasePath(), config.soloBalance());
    try {
      database.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var conn = database.open();
          var st = conn.createStatement()) {
        check(input != null, "missing /gameplay_defaults.sql");
        st.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
      }
      Constructor<GameContext> ctor =
          GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, database);
    } catch (Exception failure) {
      database.close();
      throw failure;
    }
  }

  private static void initTradeAndMailTables(Database db) throws Exception {
    TradeTransactionService.installSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      MailService.ensureSchema(conn);
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("INSERT OR IGNORE INTO ItemInfo(row_id,Id,BindType,InventoryTab,MarketCategory,MaxStackCount) VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','WEAPON',1)");
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT OR IGNORE INTO inventory_tab_map(tab_value,code) VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
    }
  }

  private static void initLiteSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, name TEXT, gold INTEGER, dia INTEGER, level INTEGER DEFAULT 1, delete_at TEXT)");
      st.execute("CREATE TABLE inventory_tab_map (tab_value INTEGER PRIMARY KEY, code TEXT)");
      st.execute("INSERT INTO inventory_tab_map VALUES (0,'EQUIPMENT_TAB'),(1,'CONSUME_TAB'),(2,'QUEST_TAB'),(3,'MATERIAL_TAB'),(4,'AVATAR_TAB')");
      st.execute("CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER, slot_key INTEGER, slot_index INTEGER, item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, item_id TEXT, item_row_id INTEGER, grade TEXT, durability REAL, stack_count INTEGER, equipped INTEGER DEFAULT 0, tab INTEGER, enhance_level INTEGER DEFAULT 0, option_choice TEXT, expire_time TEXT)");
      st.execute("CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, BindType TEXT, InventoryTab TEXT, MarketCategory TEXT, ItemLevel INTEGER DEFAULT 10, Grade TEXT DEFAULT 'RARE', MaxStackCount INTEGER DEFAULT 1, MaxPossessionLimit INTEGER DEFAULT 0, EquipInfo_MaxDurability REAL DEFAULT 100)");
      st.execute("CREATE TABLE track2_mail (id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE, milestone INTEGER NOT NULL, title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL, gold INTEGER NOT NULL CHECK(gold>=0), item TEXT NOT NULL, quantity INTEGER NOT NULL CHECK(quantity>=0), is_read INTEGER NOT NULL DEFAULT 0, claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0, UNIQUE(owner,milestone))");
      st.execute("CREATE TABLE p4_mail_delivery (owner INTEGER NOT NULL, source_key TEXT NOT NULL, mail_id INTEGER NOT NULL UNIQUE, PRIMARY KEY(owner,source_key))");
      st.execute("INSERT INTO ItemInfo VALUES (10,'Equip_Blade_01','NONE','EQUIPMENT_TAB','WEAPON',10,'RARE',1,0,100)");
      st.execute("INSERT INTO game_character(id,name,gold,dia,level) VALUES (1,'Alice',10000,1000,60),(2,'Bob',10000,1000,60),(3,'Carol',10000,1000,60)");
      MailService.ensureSchema(conn);
    }
    TradeTransactionService.installSchema(db);
  }

  private static void seedEquip(Database db, long charId, int slot, long uid, int enhance)
      throws Exception {
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_serial_hi,item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) "
        + "VALUES(" + charId + "," + (charId * 1000 + slot) + "," + slot + "," + uid
        + ",0,'Equip_Blade_01',10,'RARE',100.0,1,0,0," + enhance + ")");
  }

  private static void fillEquipBag(Database db, long charId, int count, long uidBase)
      throws Exception {
    for (int slot = 0; slot < count; slot++) {
      seedEquip(db, charId, slot, uidBase + slot, 0);
    }
  }

  private static byte[] wstrPacket(String text) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    int units = text.length() + 1;
    out.write(units & 0xFF);
    out.write((units >>> 8) & 0xFF);
    out.writeBytes(text.getBytes(StandardCharsets.UTF_16LE));
    out.write(0);
    out.write(0);
    return out.toByteArray();
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = channel.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= 6) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen = Math.min(Math.max(0, totalLen - 6), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            out.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static boolean hasDeleteReplyCode(List<Packet> replies, int expectedCode) {
    for (Packet packet : replies) {
      if (packet.opcode() == OP_DELETE_REPLY && packet.body().length >= 4) {
        byte[] b = packet.body();
        int code = (b[0] & 0xFF) | ((b[1] & 0xFF) << 8)
            | ((b[2] & 0xFF) << 16) | ((b[3] & 0xFF) << 24);
        if (code == expectedCode) {
          return true;
        }
      }
    }
    return false;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.executeUpdate(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void cleanupDbFiles(Path dir, Path dbPath) throws Exception {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    checks++;
  }
}
