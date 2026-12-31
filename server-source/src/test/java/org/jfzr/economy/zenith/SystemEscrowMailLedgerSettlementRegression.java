// 【模块职责】端到端回归验证系统邮件托管凭证泛化后对点券钻石与拍卖材料资产的核销与清算闭环。
// 【上游入口与下游输出】驱动 P12CashExchange、AuctionEscrow、MailService 与 OrdinaryMailJournal，核对复式账本与实表守恒。
// 【线程模型与不变量】每场景独占 /tmp 临时 SQLite 并在 finally 清理批写线程与文件；领件与清算后 escrow:mail:* 净额严格归 0。
// 【安全修改指南】通过 build.py 编译后运行本类，覆盖场景 A/B/C/D 及防伪 fail-closed 负向对照。
package org.jfzr.economy.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.InventoryDao;
import org.jfzr.economy.MailService;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.TradeModels.EscrowedItemSpec;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.util.SlotKey;

public final class SystemEscrowMailLedgerSettlementRegression {
  private static final String MATERIAL = "Material_Accessory_01";
  private static final String MATERIAL_ASSET = "ITEM:" + MATERIAL;
  private static int checks;

  private SystemEscrowMailLedgerSettlementRegression() {}

  public static void main(String[] args) throws Exception {
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "true");
    try {
      scenarioACashExchangeDiaOverflowMail();
      scenarioBMaterialAuctionExpireMail();
      scenarioCMaterialAuctionFullBagCancelMail();
      scenarioDSystemDiaLiquidationAndControls();
    } finally {
      if (prevStockSync == null) {
        System.clearProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
      } else {
        System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      }
    }
    System.out.printf("PASS SystemEscrowMailLedgerSettlementRegression checks=%d%n", checks);
  }

  private static void scenarioACashExchangeDiaOverflowMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sys-escrow-a-");
    Path dbPath = dir.resolve("scenario-a.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db);
      seedCharacters(db);
      Session seller = session(201, 1001, "SellerA");
      Session buyer = session(202, 1002, "BuyerA");
      Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
          new PacketWriter().u32(1000).u32(250).u32(24).toByteArray());
      long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
      check(((Number) reg.get("Result")).intValue() == 0 && orderId > 0L, "场景A: 卖方挂单成功");

      exec(db, "UPDATE game_character SET dia=" + ((long) Integer.MAX_VALUE - 10L) + " WHERE id=201");
      Map<String, Object> buy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
          new PacketWriter().u64(orderId).u32(1000).u32(250).toByteArray());
      check(((Number) buy.get("Result")).intValue() == 0, "场景A: 满点券退邮成交成功");

      long mailId = queryLong(db, """
          SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id
           WHERE m.owner=201 AND m.gold=0 AND c.dia=250 AND c.mail_kind='CASH_EXCHANGE'
           ORDER BY m.id DESC LIMIT 1
          """);
      String escrowAcct = "escrow:mail:201:" + mailId;
      check(mailId > 0L && accountAssetNet(db, escrowAcct, "DIA", 0L) == 250L,
          "场景A: 领件前 escrow:mail DIA 净额为 250");
      check(queryLong(db,
          "SELECT pair_no FROM economy_double_entry_journal WHERE sink_account=? AND side=1",
          escrowAcct) == 2L, "场景A: 同事务 DIA 邮件分录 pair_no=2");

      exec(db, "UPDATE game_character SET dia=100 WHERE id=201");
      new MailService(db).claimDetailed(201L, mailId);
      check(queryLong(db, "SELECT dia FROM game_character WHERE id=201") == 350L,
          "场景A: 领件后卖方 dia 实增 250");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + mailId) == 1L, "场景A: 写入 ordinary-mail:claim 分录");
      check(accountAssetNet(db, escrowAcct, "DIA", 0L) == 0L,
          "场景A: 领件后 escrow:mail DIA 净额归零");
      assertDoubleEntryBalanced(db, "场景A");
    } finally {
      cleanup(db, dir, dbPath);
    }
  }

  private static void scenarioBMaterialAuctionExpireMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sys-escrow-b-");
    Path dbPath = dir.resolve("scenario-b.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db);
      seedAuctionSchema(db);
      seedCharacters(db);
      long rowId = insertMaterial(db, 201L, 0, 81001L, 5);
      TradeModels.runImmediate(db, conn -> {
        AuctionEscrow.register(conn, 201L, rowId, 5, 200L, 1_700_000_000L);
        return null;
      });
      check(AuctionEscrow.expireListings(db, 1_800_000_000L, 10) == 1, "场景B: 到期退回 1 笔挂单");
      long mailId = queryLong(db,
          "SELECT mail_id FROM mail_attachments WHERE item_uid=81001 AND state='HELD'");
      String escrowAcct = "escrow:mail:201:" + mailId;
      check(mailId > 0L && accountAssetNet(db, escrowAcct, MATERIAL_ASSET, 81001L) == 5L,
          "场景B: 领件前 escrow:mail 物品净额为 5");

      var detail = new MailService(db).claimDetailed(201L, mailId);
      check(detail.grants().size() == 1 && detail.grants().getFirst().added() == 5,
          "场景B: 领件恢复 5 个材料入包");
      check(queryLong(db,
          "SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=201 AND item_id=?",
          MATERIAL) == 5L, "场景B: 背包材料实增 5");
      check(accountAssetNet(db, escrowAcct, MATERIAL_ASSET, 81001L) == 0L,
          "场景B: 领件后 escrow:mail 物品净额归零");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + mailId) == 1L, "场景B: 写入 ordinary-mail:claim 分录");
      assertDoubleEntryBalanced(db, "场景B");
    } finally {
      cleanup(db, dir, dbPath);
    }
  }

  private static void scenarioCMaterialAuctionFullBagCancelMail() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sys-escrow-c-");
    Path dbPath = dir.resolve("scenario-c.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db);
      seedAuctionSchema(db);
      seedCharacters(db);
      for (int slot = 0; slot < InventoryDao.SLOT_COUNT; slot++) {
        insertMaterial(db, 201L, slot, 83000L + slot, 1);
      }
      var spec = new EscrowedItemSpec(
          82001L, 82001L, MATERIAL, 1L, "MIDDLE", 80.25, 5, 0, null, 3, 0);
      long mailId = TradeModels.runImmediate(db, conn -> {
        long id = MailService.deliverEscrowedItem(
            conn, 201L, "auction:escrow-cancel:901", "拍卖取消退回",
            "背包已满，已将取消挂牌的材料退回至邮件。", 0, 0L, 0L, "拍卖行", "AUCTION", spec);
        new UnifiedGameLedgerRepository(conn, 0x9E6C, "auction:release:901:5")
            .transfer("auction:901", "escrow:mail:201:" + id, MATERIAL_ASSET, 82001L, 5, 0, 5);
        return id;
      });
      String escrowAcct = "escrow:mail:201:" + mailId;
      check(mailId > 0L && accountAssetNet(db, escrowAcct, MATERIAL_ASSET, 82001L) == 5L,
          "场景C: 满包取消退邮后 escrow:mail 持有 5 个材料");

      exec(db, "DELETE FROM character_inventory WHERE character_id=201 AND tab=3 AND slot_index=0");
      var detail = new MailService(db).claimDetailed(201L, mailId);
      check(detail.grants().size() == 1 && detail.grants().getFirst().added() == 5,
          "场景C: 腾出空位领件恢复 5 个材料");
      check(accountAssetNet(db, escrowAcct, MATERIAL_ASSET, 82001L) == 0L,
          "场景C: 领件后 escrow:mail 物品净额归零");
      check(queryLong(db, "SELECT COUNT(*) FROM economy_ledger_tx WHERE request_key=?",
          "ordinary-mail:claim:201:" + mailId) == 1L, "场景C: 写入 ordinary-mail:claim 分录");
      assertDoubleEntryBalanced(db, "场景C");
    } finally {
      cleanup(db, dir, dbPath);
    }
  }

  private static void scenarioDSystemDiaLiquidationAndControls() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-sys-escrow-d-");
    Path dbPath = dir.resolve("scenario-d.db");
    Database db = new Database(dbPath.toString());
    try {
      seedBaseSchema(db);
      seedCharacters(db);
      MailService mail = new MailService(db);

      verifySystemDiaLiquidation(db);
      verifyOrdinaryAndUnbookedControls(db, mail);
      verifyReplayAndForgeryRejected(db, mail);
      assertDoubleEntryBalanced(db, "场景D");
    } finally {
      cleanup(db, dir, dbPath);
    }
  }

  private static void verifySystemDiaLiquidation(Database db) throws Exception {
    Session seller = session(201, 1001, "SellerD");
    Session buyer = session(202, 1002, "BuyerD");
    Map<String, Object> reg = dispatch(db, seller, P12EconomyService.OP_CASH_EXCHANGE_REGISTER,
        new PacketWriter().u32(1000).u32(250).u32(24).toByteArray());
    long orderId = ((Number) reg.get("CashExchangeSerial")).longValue();
    exec(db, "UPDATE game_character SET dia=" + ((long) Integer.MAX_VALUE - 5L) + " WHERE id=201");
    Map<String, Object> buy = dispatch(db, buyer, P12EconomyService.OP_CASH_EXCHANGE_BUY_GOLD,
        new PacketWriter().u64(orderId).u32(1000).u32(250).toByteArray());
    check(((Number) buy.get("Result")).intValue() == 0, "场景D: 未领 DIA 退邮成交成功");

    long mailId = queryLong(db, """
        SELECT m.id FROM track2_mail m JOIN mail_currency_meta c ON c.mail_id=m.id
         WHERE m.owner=201 AND m.gold=0 AND c.dia=250 AND c.mail_kind='CASH_EXCHANGE'
         ORDER BY m.id DESC LIMIT 1
        """);
    String escrowAcct = "escrow:mail:201:" + mailId;
    long orphanBefore = accountAssetNet(db, "system:orphan_escrow", "DIA", 0L);
    int liquidated = TradeModels.runImmediate(
        db, conn -> MailService.returnUnclaimedPlayerMailForCharacter(conn, 201L));
    check(liquidated == 1, "场景D: 清理 1 封未领系统 DIA 邮件");
    check(accountAssetNet(db, escrowAcct, "DIA", 0L) == 0L,
        "场景D: 清算后真实 escrow:mail DIA 净额归零");
    check(accountAssetNet(db, "system:orphan_escrow", "DIA", 0L) - orphanBefore == 250L,
        "场景D: 清算后 system:orphan_escrow DIA 增加 250");
  }

  private static void verifyOrdinaryAndUnbookedControls(Database db, MailService mail) throws Exception {
    exec(db, "UPDATE game_character SET gold=50000, dia=500 WHERE id=201");
    exec(db, "UPDATE game_character SET gold=50000, dia=500 WHERE id=202");
    var sent = mail.sendMail(201L, "BuyerD", "普通玩家信", "附金币与钻石", 100, 20L, 0L, List.of());
    String playerEscrow = "escrow:mail:202:" + sent.mailId();
    check(accountAssetNet(db, playerEscrow, "GOLD", 0L) == 100L
        && accountAssetNet(db, playerEscrow, "DIA", 0L) == 20L, "场景D: 普通玩家邮件托管入账");
    mail.claimDetailed(202L, sent.mailId());
    check(accountAssetNet(db, playerEscrow, "GOLD", 0L) == 0L
        && accountAssetNet(db, playerEscrow, "DIA", 0L) == 0L, "场景D: 普通玩家邮件领件归零");

    long journalBefore = queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal");
    long rewardId = TradeModels.runImmediate(db, conn -> MailService.deliverCurrencyMail(
        conn, 201L, "sys:reward:unbooked:1", "无账本奖励", "测试奖励", 50, 30L, 0L, "系统", "SYSTEM"));
    try (Connection conn = db.open()) {
      var msg = new MailService.Message(rewardId, "无账本奖励", "测试奖励", 0L, 50, "", 0, false, false);
      check(OrdinaryMailJournal.bookedEscrow(conn, 201L, msg, 30L, List.of()) == null,
          "场景D: 无账本系统奖励邮件 bookedEscrow 返回 null");
    }
    mail.claimDetailed(201L, rewardId);
    check(queryLong(db, "SELECT COUNT(*) FROM economy_double_entry_journal") == journalBefore,
        "场景D: 无账本系统奖励领件不写入多余分录");
  }

  private static void verifyReplayAndForgeryRejected(Database db, MailService mail) throws Exception {
    long goldMailId = TradeModels.runImmediate(db, conn -> {
      long id = MailService.deliverCurrencyMail(
          conn, 201L, "sys:valid:auction-gold", "拍卖收益", "测试", 400, 0L, 0L, "拍卖行", "AUCTION");
      new UnifiedGameLedgerRepository(conn, 0x3356, "valid:3356:" + id)
          .transfer("character:202", "escrow:mail:201:" + id, "GOLD", 0L, 400L, 100L, 400L);
      return id;
    });
    mail.claimDetailed(201L, goldMailId);
    try (Connection conn = db.open()) {
      var claimedMsg = new MailService.Message(goldMailId, "拍卖收益", "测试", 0L, 400, "", 0, true, true);
      expectInvalidSettlement(
          () -> OrdinaryMailJournal.bookedEscrow(conn, 201L, claimedMsg, 0L, List.of()),
          "场景D: 已核销系统邮件重放 bookedEscrow 被拒绝");
    }

    assertForgedMailRejected(db, mail, 201L, "forged:cb21-gold", 400, 0L,
        0xCB21, "character:202", "GOLD", 400L, "场景D: 0xCB21 跨资产 GOLD 伪造被拒绝");
    assertForgedMailRejected(db, mail, 201L, "forged:9e6c-gold", 400, 0L,
        0x9E6C, "auction:77", "GOLD", 400L, "场景D: 0x9E6C 非物品资产伪造被拒绝");
    assertForgedMailRejected(db, mail, 201L, "forged:amount-mismatch", 0, 250L,
        0xCB21, "character:202", "DIA", 200L, "场景D: 金额不符伪造被拒绝");

    try (Connection conn = db.open()) {
      String sink = "escrow:mail:201:99001";
      new UnifiedGameLedgerRepository(conn, 0x9E6C, "forged:extra-item:99001")
          .transfer("auction:88", sink, MATERIAL_ASSET, 99001L, 3L, 0L, 3L);
      var msg = new MailService.Message(99001L, "t", "c", 0L, 0, MATERIAL, 3, false, false);
      List<EscrowedItemSpec> extra = List.of(
          new EscrowedItemSpec(99001L, 99001L, MATERIAL, 1L, "MIDDLE", 80.0, 3, 0, null, 3, 0),
          new EscrowedItemSpec(99002L, 99002L, MATERIAL, 1L, "MIDDLE", 80.0, 1, 0, null, 3, 1));
      expectInvalidSettlement(
          () -> OrdinaryMailJournal.bookedEscrow(conn, 201L, msg, 0L, extra),
          "场景D: 邮件携带账本未覆盖的多余附件被拒绝");
    }
  }

  private static void assertForgedMailRejected(
      Database db, MailService mail, long recipient, String key, int gold, long dia,
      int opcode, String source, String asset, long amount, String label) throws Exception {
    long mailId = TradeModels.runImmediate(db, conn -> {
      long id = MailService.deliverCurrencyMail(
          conn, recipient, key, "Forged", "Forged", gold, dia, 0L, "系统", "SYSTEM");
      new UnifiedGameLedgerRepository(conn, opcode, "forged:" + key + ":" + id)
          .transfer(source, "escrow:mail:" + recipient + ":" + id, asset, 0L, amount, 0L, amount);
      return id;
    });
    expectInvalidSettlement(() -> mail.claimDetailed(recipient, mailId), label);
    check(queryLong(db, "SELECT claimed FROM track2_mail WHERE id=?", mailId) == 0L,
        label + " (claimed 已回滚)");
  }

  private static void seedBaseSchema(Database db) throws Exception {
    exec(db, "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE,"
        + " cash_point INTEGER NOT NULL DEFAULT 0, banned INTEGER NOT NULL DEFAULT 0)");
    exec(db, "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
        + " name TEXT, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0,"
        + " delete_at TEXT, updated_at TEXT)");
    exec(db, """
        CREATE TABLE IF NOT EXISTS track2_mail(
          id INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, milestone INTEGER NOT NULL,
          title TEXT NOT NULL, message TEXT NOT NULL, sent_at INTEGER NOT NULL,
          gold INTEGER NOT NULL DEFAULT 0, item TEXT NOT NULL DEFAULT '',
          quantity INTEGER NOT NULL DEFAULT 0, is_read INTEGER NOT NULL DEFAULT 0,
          claimed INTEGER NOT NULL DEFAULT 0, deleted INTEGER NOT NULL DEFAULT 0)
        """);
    exec(db, """
        CREATE TABLE IF NOT EXISTS p4_mail_delivery(
          owner INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          source_key TEXT NOT NULL, mail_id INTEGER NOT NULL,
          PRIMARY KEY(owner, source_key))
        """);
    try (Connection conn = db.open()) {
      MailService.ensureSchema(conn);
      LedgerSchema.install(conn);
    }
  }

  private static void seedAuctionSchema(Database db) throws Exception {
    exec(db, """
        CREATE TABLE character_inventory(
          id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER REFERENCES game_character(id),
          slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,
          item_serial_hi INTEGER NOT NULL DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER,
          grade TEXT NOT NULL DEFAULT 'MIDDLE', durability REAL NOT NULL DEFAULT 80.25,
          stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, tab INTEGER NOT NULL,
          enhance_level INTEGER NOT NULL DEFAULT 0, expire_time TEXT, option_choice TEXT)
        """);
    exec(db, "CREATE UNIQUE INDEX occupied ON character_inventory(character_id,tab,slot_index) WHERE equipped=0");
    exec(db, """
        CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT NOT NULL, InventoryTab TEXT,
          BindType TEXT DEFAULT 'NONE', MarketCategory TEXT DEFAULT '050200',
          MaxStackCount INTEGER DEFAULT 9999, MaxPossessionLimit INTEGER DEFAULT 29997)
        """);
    exec(db, "INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES(1,'Material_Accessory_01','MATERIAL_TAB')");
    exec(db, """
        CREATE TABLE p9_trades(
          oid INTEGER PRIMARY KEY AUTOINCREMENT, owner INTEGER NOT NULL, item TEXT NOT NULL,
          qty INTEGER NOT NULL, price INTEGER NOT NULL, expires INTEGER NOT NULL)
        """);
  }

  private static void seedCharacters(Database db) throws Exception {
    exec(db, "INSERT INTO account(id,login,cash_point,banned) VALUES(1001,'seller',0,0),(1002,'buyer',0,0)");
    exec(db, "INSERT INTO game_character(id,account_id,name,gold,dia)"
        + " VALUES(201,1001,'SellerD',100000,1000),(202,1002,'BuyerD',100000,1000)");
  }

  private static long insertMaterial(Database db, long charId, int slot, long uid, int qty)
      throws Exception {
    return TradeModels.runImmediate(db, conn -> {
      try (PreparedStatement ps = conn.prepareStatement("""
          INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,item_serial_hi,
            item_id,item_row_id,grade,durability,stack_count,equipped,tab)
          VALUES(?,?,?,?,?, ?,1,'MIDDLE',80.25,?,0,3) RETURNING id
          """)) {
        ps.setLong(1, charId);
        ps.setInt(2, SlotKey.of(slot));
        ps.setInt(3, slot);
        ps.setLong(4, uid & 0xFFFFFFFFL);
        ps.setLong(5, uid >>> 32);
        ps.setString(6, MATERIAL);
        ps.setInt(7, qty);
        try (ResultSet rs = ps.executeQuery()) {
          rs.next();
          return rs.getLong(1);
        }
      }
    });
  }

  private static Session session(int charId, long accId, String name) {
    Session s = new Session("sys-escrow-" + charId, null, null);
    s.characterId(charId);
    s.accountId(accId);
    s.playerSerial(charId * 10);
    s.account(name);
    return s;
  }

  private static Map<String, Object> dispatch(Database db, Session actor, int opcode, byte[] body) {
    List<Packet> sink = new ArrayList<>();
    P12WaveRouter.dispatch(db, actor, new Packet(opcode, body), sink::add);
    check(!sink.isEmpty(), "路由应返回响应包 opcode=0x" + Integer.toHexString(opcode));
    return P12BinaryWireCodec.decodeReply(P12BinaryWireCodec.route(opcode), sink.getFirst().body());
  }

  private static long accountAssetNet(Database db, String account, String asset, long itemUid)
      throws Exception {
    return queryLong(db, """
        SELECT COALESCE(SUM(CASE
          WHEN sink_account=? AND side=1 THEN delta_amount
          WHEN source_account=? AND side=-1 THEN delta_amount
          ELSE 0 END), 0)
        FROM economy_double_entry_journal
        WHERE asset_type=? AND item_uid=?
        """, account, account, asset, itemUid);
  }

  private static void assertDoubleEntryBalanced(Database db, String label) throws Exception {
    long unbalanced = queryLong(db, """
        SELECT COUNT(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no HAVING count(*)<>2 OR sum(delta_amount)<>0
        )
        """);
    check(unbalanced == 0L, label + ": 全库双录借贷严格守恒");
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void cleanup(Database db, Path dir, Path dbPath) throws Exception {
    P12WaveRouter.shutdownBatchEngine(db);
    P12EconomyService.clearArbitrageCache(db);
    db.close();
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
    Files.deleteIfExists(dir);
  }

  private interface ThrowingAction {
    void run() throws Exception;
  }

  private static void expectInvalidSettlement(ThrowingAction action, String label) {
    try {
      action.run();
    } catch (SQLException expected) {
      check("Invalid booked ordinary mail settlement".equals(expected.getMessage()),
          label + " (message=" + expected.getMessage() + ")");
      return;
    } catch (Exception other) {
      throw new AssertionError("Expected SQLException for " + label + " but got " + other, other);
    }
    throw new AssertionError("Expected SQLException but succeeded: " + label);
  }

  private static void check(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("SystemEscrowMailLedgerSettlementRegression failed: " + label);
    }
  }
}
