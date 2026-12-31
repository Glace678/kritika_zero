/* 【模块职责】验证 L116 只读多源账本适配器的四类通道折叠、角色账号合并、跨通道 4 跳洗金及零写 SQL 约束。
 * 【上游入口与下游输出】在临时只读 SQLite 库复现 LedgerSchema、p12_market_deal_history 与 game_character；无外部依赖。
 * 【线程模型与不变量】单线程隔离临时库测试，所有断言均在 mode=ro 或 PRAGMA query_only=ON 连接上执行。
 * 【安全修改指南】运行 python3 server-source/build.py 后使用 javac+java 执行本测试类。
 */

package org.jfzr.forensics;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AccountTransferEdge;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.AuctionPriceEvent;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.Channel;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.GuildRelayAlert;
import org.jfzr.forensics.L116LedgerReadOnlyAdapter.LedgerSnapshot;

public final class L116LedgerReadOnlyAdapterTest {
  private static final long BASE_MS = 1_800_000_000_000L;
  private static final Pattern WRITE_SQL_PATTERN = Pattern.compile(
      "\"[^\"]*\\b(INSERT\\s+INTO|UPDATE\\s+\\w+\\s+SET|DELETE\\s+FROM|CREATE\\s+TABLE|DROP\\s+TABLE|ALTER\\s+TABLE|REPLACE\\s+INTO)\\b[^\"]*\"",
      Pattern.CASE_INSENSITIVE);
  private static int checks;

  private L116LedgerReadOnlyAdapterTest() {}

  public static void main(String[] args) throws Exception {
    testReadOnlyEnforcement();
    testTradeFolding();
    testMailFoldingAndReturnChains();
    testAuctionFoldingAndFullWalletFallback();
    testGuildRelayAndStageClearSources();
    testFourHopCrossChannelLaunderingAndAccountMerge();
    testStaticZeroWriteSql();
    System.out.printf("PASS L116LedgerReadOnlyAdapterTest checks=%d%n", checks);
  }

  private static void testReadOnlyEnforcement() throws Exception {
    Path dbFile = Files.createTempFile("l116-ro-", ".db");
    try {
      try (Connection rw = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
        installSchemas(rw);
        boolean rejected = false;
        try {
          L116LedgerReadOnlyAdapter.readWindow(rw, BASE_MS, BASE_MS + 10_000L);
        } catch (SQLException expected) {
          rejected = true;
        }
        check(rejected, "Writable JDBC connection must be rejected");
      }
      try (Connection ro = DriverManager.getConnection("jdbc:sqlite:file:" + dbFile + "?mode=ro")) {
        LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 10_000L);
        check(snap.transfers().isEmpty(), "mode=ro connection succeeds on empty ledger");
      }
      try (Connection mem = DriverManager.getConnection("jdbc:sqlite::memory:")) {
        installSchemas(mem);
        try (Statement st = mem.createStatement()) {
          st.execute("PRAGMA query_only = ON");
        }
        LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(mem, BASE_MS, BASE_MS + 10_000L);
        check(snap.transfers().isEmpty(), "PRAGMA query_only=ON connection succeeds");
      }
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testTradeFolding() throws Exception {
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 1, "Alice", 1001);
      insertChar(conn, 2, "Bob", 1002);
      // One-way DIA trade with 5% system:trade_fee
      long tx1 = insertTx(conn, BASE_MS + 1000L, 0x5005, "trade:T1");
      insertPair(conn, tx1, BASE_MS + 1000L, "character:Alice", "trade:T1", "DIA", 0, 1000, 0x5005, 1);
      insertPair(conn, tx1, BASE_MS + 1000L, "trade:T1", "character:2", "DIA", 0, 950, 0x5005, 2);
      insertPair(conn, tx1, BASE_MS + 1000L, "trade:T1", "system:trade_fee", "DIA", 0, 50, 0x5005, 3);
      // Two-way GOLD swap
      long tx2 = insertTx(conn, BASE_MS + 2000L, 0x5005, "trade:T2");
      insertPair(conn, tx2, BASE_MS + 2000L, "character:1", "trade:T2", "GOLD", 0, 500, 0x5005, 1);
      insertPair(conn, tx2, BASE_MS + 2000L, "character:2", "trade:T2", "GOLD", 0, 200, 0x5005, 2);
      insertPair(conn, tx2, BASE_MS + 2000L, "trade:T2", "character:2", "GOLD", 0, 500, 0x5005, 3);
      insertPair(conn, tx2, BASE_MS + 2000L, "trade:T2", "character:1", "GOLD", 0, 200, 0x5005, 4);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 10_000L);
      check(snap.transfers().size() == 3, "Trade folding emits 3 net edges and excludes system:trade_fee");
      check(hasEdge(snap.transfers(), "account:1001", "account:1002", Channel.TRADE, "DIA", 950, BASE_MS + 1000L),
          "DIA trade folds character:Alice->trade:T1->character:2 as account:1001->account:1002 net 950");
      check(hasEdge(snap.transfers(), "account:1001", "account:1002", Channel.TRADE, "GOLD", 500, BASE_MS + 2000L),
          "Two-way GOLD trade forward leg folded");
      check(hasEdge(snap.transfers(), "account:1002", "account:1001", Channel.TRADE, "GOLD", 200, BASE_MS + 2000L),
          "Two-way GOLD trade reverse leg folded");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testMailFoldingAndReturnChains() throws Exception {
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 1, "Sender", 1001);
      insertChar(conn, 2, "RecvA", 1002);
      insertChar(conn, 3, "RecvB", 1003);
      // 1. Normal send + claim
      long tx1 = insertTx(conn, BASE_MS + 1000L, 0x59D4, "ordinary-mail:send:2:10");
      insertPair(conn, tx1, BASE_MS + 1000L, "character:1", "escrow:mail:2:10", "GOLD", 0, 5000, 0x59D4, 1);
      long tx2 = insertTx(conn, BASE_MS + 2000L, 0x3096, "ordinary-mail:claim:2:10");
      insertPair(conn, tx2, BASE_MS + 2000L, "escrow:mail:2:10", "character:2", "GOLD", 0, 5000, 0x3096, 1);
      // 2. Unclaimed mail (must be ignored)
      long tx3 = insertTx(conn, BASE_MS + 3000L, 0x59D4, "ordinary-mail:send:2:11");
      insertPair(conn, tx3, BASE_MS + 3000L, "character:1", "escrow:mail:2:11", "GOLD", 0, 7777, 0x59D4, 1);
      // 3. Returned to sender self-loop (must be ignored)
      long tx4 = insertTx(conn, BASE_MS + 4000L, 0x59D4, "ordinary-mail:send:2:12");
      insertPair(conn, tx4, BASE_MS + 4000L, "character:1", "escrow:mail:2:12", "GOLD", 0, 8888, 0x59D4, 1);
      long tx5 = insertTx(conn, BASE_MS + 5000L, 0x3097, "ordinary-mail:return:2:12");
      insertPair(conn, tx5, BASE_MS + 5000L, "escrow:mail:2:12", "escrow:mail:1:13", "GOLD", 0, 8888, 0x3097, 1);
      long tx6 = insertTx(conn, BASE_MS + 6000L, 0x3096, "ordinary-mail:claim:1:13");
      insertPair(conn, tx6, BASE_MS + 6000L, "escrow:mail:1:13", "character:1", "GOLD", 0, 8888, 0x3096, 1);
      // 4. Multi-hop return chain claimed by 3rd account
      long tx7 = insertTx(conn, BASE_MS + 7000L, 0x59D4, "ordinary-mail:send:2:14");
      insertPair(conn, tx7, BASE_MS + 7000L, "character:1", "escrow:mail:2:14", "GOLD", 0, 9999, 0x59D4, 1);
      long tx8 = insertTx(conn, BASE_MS + 8000L, 0x3097, "ordinary-mail:return:2:14");
      insertPair(conn, tx8, BASE_MS + 8000L, "escrow:mail:2:14", "escrow:mail:3:15", "GOLD", 0, 9999, 0x3097, 1);
      long tx9 = insertTx(conn, BASE_MS + 9000L, 0x3096, "ordinary-mail:claim:3:15");
      insertPair(conn, tx9, BASE_MS + 9000L, "escrow:mail:3:15", "character:3", "GOLD", 0, 9999, 0x3096, 1);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 20_000L);
      check(snap.transfers().size() == 2, "Only claimed non-self-loop mail transfers are emitted");
      check(hasEdge(snap.transfers(), "account:1001", "account:1002", Channel.MAIL, "GOLD", 5000, BASE_MS + 2000L),
          "Normal mail send+claim folded accurately");
      check(hasEdge(snap.transfers(), "account:1001", "account:1003", Channel.MAIL, "GOLD", 9999, BASE_MS + 9000L),
          "Multi-hop mail return chain folded accurately");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testAuctionFoldingAndFullWalletFallback() throws Exception {
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 10, "Seller", 1010);
      insertChar(conn, 20, "Buyer", 1020);
      // 1. AuctionEscrow normal wallet with 5% fee
      long tx1 = insertTx(conn, BASE_MS + 1000L, 0x3356, "auction:release:501:2");
      insertPair(conn, tx1, BASE_MS + 1000L, "character:20", "character:10", "GOLD", 0, 9500, 0x3356, 1);
      insertPair(conn, tx1, BASE_MS + 1000L, "character:20", "system:auction_fee", "GOLD", 0, 500, 0x3356, 2);
      insertPair(conn, tx1, BASE_MS + 1000L, "auction:501", "character:20", "ITEM:Material_01", 7001, 2, 0x3356, 3);
      insertDeal(conn, "AUCTION_ESCROW", 501, "Material_01", 5000, 2, 10, 20, (BASE_MS + 1000L) / 1000L);
      // 2. AuctionEscrow full-wallet fallback to escrow:mail + later claim
      long tx2 = insertTx(conn, BASE_MS + 2000L, 0x3356, "auction:release:502:1");
      insertPair(conn, tx2, BASE_MS + 2000L, "character:20", "escrow:mail:10:9001", "GOLD", 0, 19000, 0x3356, 1);
      insertPair(conn, tx2, BASE_MS + 2000L, "character:20", "system:auction_fee", "GOLD", 0, 1000, 0x3356, 2);
      insertDeal(conn, "AUCTION_ESCROW", 502, "Material_02", 20000, 1, 10, 20, (BASE_MS + 2000L) / 1000L);
      long tx3 = insertTx(conn, BASE_MS + 3000L, 0x3096, "ordinary-mail:claim:10:9001");
      insertPair(conn, tx3, BASE_MS + 3000L, "escrow:mail:10:9001", "character:10", "GOLD", 0, 19000, 0x3096, 1);
      // 3. Phase9Auction buyout recorded only in p12_market_deal_history (same ref_id=501 to test no collision)
      insertDeal(conn, "AUCTION_BUYOUT", 501, "Blade_Mythic", 50000, 1, 10, 20, (BASE_MS + 4000L) / 1000L);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 10_000L);
      check(snap.auctionPrices().size() == 3, "All 3 auction price events loaded from p12_market_deal_history");
      check(snap.transfers().size() == 3, "Exactly 3 AUCTION edges (no fee edges, no duplicate MAIL edge)");
      AccountTransferEdge e1 = findEdge(snap.transfers(), "account:1020", "account:1010", Channel.AUCTION, 9500);
      check(e1 != null && e1.auctionMeta() != null && "Material_01".equals(e1.auctionMeta().itemId())
          && e1.auctionMeta().unitPrice() == 5000 && e1.auctionMeta().quantity() == 2,
          "Normal AuctionEscrow edge carries item_id/unit_price/quantity metadata");
      AccountTransferEdge e2 = findEdge(snap.transfers(), "account:1020", "account:1010", Channel.AUCTION, 19000);
      check(e2 != null && e2.auctionMeta() != null && "Material_02".equals(e2.auctionMeta().itemId()),
          "Full-wallet auction mail fallback folded as AUCTION with metadata");
      AccountTransferEdge e3 = findEdge(snap.transfers(), "account:1020", "account:1010", Channel.AUCTION, 50000);
      check(e3 != null && e3.auctionMeta() != null && "Blade_Mythic".equals(e3.auctionMeta().itemId())
          && e3.timestampMs() == BASE_MS + 4000L,
          "Phase9Auction buyout normalized from epoch-seconds and emitted as AUCTION edge");
      AuctionPriceEvent p3 = snap.auctionPrices().get(2);
      check(p3.settledAtMs() == BASE_MS + 4000L && p3.grossAmount() == 50000,
          "AuctionPriceEvent normalizes epoch-second settled_at to ms");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testGuildRelayAndStageClearSources() throws Exception {
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 1, "Farmer1", 1001);
      insertChar(conn, 2, "Farmer2", 1002);
      insertChar(conn, 3, "Boss", 1003);
      // Legitimate stage clear gold source
      long tx0 = insertTx(conn, BASE_MS + 500L, 0x3BBF, "stage:clear-gold:1:run1");
      insertPair(conn, tx0, BASE_MS + 500L, "system:stage_clear", "character:1", "GOLD", 0, 12000, 0x3BBF, 1);
      // Guild creation fee (system sink -> excluded from transfers)
      long txFee = insertTx(conn, BASE_MS + 600L, 0x1080, "guild:creation:gold:77");
      insertPair(conn, txFee, BASE_MS + 600L, "character:1", "system:guild_creation", "GOLD", 0, 5000, 0x1080, 1);
      // Multi-account guild treasury funding + single-target disbursement
      long tx1 = insertTx(conn, BASE_MS + 1000L, 0x7001, "guild:deposit:1");
      insertPair(conn, tx1, BASE_MS + 1000L, "character:1", "guild:77", "DIA", 0, 4000, 0x7001, 1);
      long tx2 = insertTx(conn, BASE_MS + 2000L, 0x7001, "guild:deposit:2");
      insertPair(conn, tx2, BASE_MS + 2000L, "character:2", "guild:77", "DIA", 0, 6000, 0x7001, 1);
      long tx3 = insertTx(conn, BASE_MS + 3000L, 0x7002, "guild:dia:dist:req1");
      insertPair(conn, tx3, BASE_MS + 3000L, "guild:77", "character:3", "DIA", 0, 9500, 0x7002, 1);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 10_000L);
      check(snap.stageClearSources().size() == 1 && snap.stageClearSources().get(0).legitimateSource(),
          "system:stage_clear captured as legitimate source");
      check(snap.legitimateGoldByAccount().getOrDefault("account:1001", 0L) == 12000L,
          "legitimateGoldByAccount accumulates stage_clear GOLD for account:1001");
      check(snap.transfers().size() == 3, "Guild in/out edges preserved and guild_creation sink excluded");
      check(snap.guildRelays().size() == 1, "Multi-contributor guild relay pattern detected");
      GuildRelayAlert alert = snap.guildRelays().get(0);
      check("guild:77".equals(alert.guildNode()) && "account:1003".equals(alert.targetAccount())
          && alert.contributorAccounts().equals(Set.of("account:1001", "account:1002"))
          && alert.totalInflow() == 10000L && alert.targetOutflow() == 9500L,
          "GuildRelayAlert accurately identifies guild, contributors, target, and amounts");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testFourHopCrossChannelLaunderingAndAccountMerge() throws Exception {
    Path dbFile = createSeededDb(conn -> {
      insertChar(conn, 21, "Bot1", 2001);
      insertChar(conn, 22, "MuleMain", 2002);
      insertChar(conn, 220, "MuleAlt", 2002); // same account_id = 2002!
      insertChar(conn, 23, "Broker", 2003);
      insertChar(conn, 24, "Whale", 2004);
      insertChar(conn, 25, "Cashout", 2005);

      // Hop 1 (TRADE): acc 2001 (char 21) -> acc 2002 (char 22)
      long t1 = insertTx(conn, BASE_MS + 1000L, 0x5005, "trade:L1");
      insertPair(conn, t1, BASE_MS + 1000L, "character:21", "trade:L1", "GOLD", 0, 100_000, 0x5005, 1);
      insertPair(conn, t1, BASE_MS + 1000L, "trade:L1", "character:22", "GOLD", 0, 100_000, 0x5005, 2);

      // Hop 2 (MAIL): acc 2002 alt (char 220) -> acc 2003 (char 23)
      long t2a = insertTx(conn, BASE_MS + 2000L, 0x59D4, "ordinary-mail:send:23:401");
      insertPair(conn, t2a, BASE_MS + 2000L, "character:220", "escrow:mail:23:401", "GOLD", 0, 95_000, 0x59D4, 1);
      long t2b = insertTx(conn, BASE_MS + 2500L, 0x3096, "ordinary-mail:claim:23:401");
      insertPair(conn, t2b, BASE_MS + 2500L, "escrow:mail:23:401", "character:23", "GOLD", 0, 95_000, 0x3096, 1);

      // Hop 3 (AUCTION full-wallet mail fallback): acc 2003 (char 23) -> acc 2004 (char 24)
      long t3a = insertTx(conn, BASE_MS + 3000L, 0x3356, "auction:release:808:1");
      insertPair(conn, t3a, BASE_MS + 3000L, "character:23", "escrow:mail:24:402", "GOLD", 0, 90_000, 0x3356, 1);
      insertPair(conn, t3a, BASE_MS + 3000L, "character:23", "system:auction_fee", "GOLD", 0, 5_000, 0x3356, 2);
      insertDeal(conn, "AUCTION_ESCROW", 808, "Material_Trash", 95_000, 1, 24, 23, (BASE_MS + 3000L) / 1000L);
      long t3b = insertTx(conn, BASE_MS + 3500L, 0x3096, "ordinary-mail:claim:24:402");
      insertPair(conn, t3b, BASE_MS + 3500L, "escrow:mail:24:402", "character:24", "GOLD", 0, 90_000, 0x3096, 1);

      // Hop 4 (GUILD): acc 2004 (char 24) -> guild:88 -> acc 2005 (char 25)
      long t4a = insertTx(conn, BASE_MS + 4000L, 0x7001, "guild:deposit:24");
      insertPair(conn, t4a, BASE_MS + 4000L, "character:24", "guild:88", "GOLD", 0, 85_000, 0x7001, 1);
      long t4b = insertTx(conn, BASE_MS + 4500L, 0x7002, "guild:gold:dist:25");
      insertPair(conn, t4b, BASE_MS + 4500L, "guild:88", "character:25", "GOLD", 0, 85_000, 0x7002, 1);
    });
    try (Connection ro = openReadOnly(dbFile)) {
      LedgerSnapshot snap = L116LedgerReadOnlyAdapter.readWindow(ro, BASE_MS, BASE_MS + 10_000L);
      List<AccountTransferEdge> edges = snap.accountLevelEdges();
      check(edges.size() == 4, "4-hop cross-channel chain folds to 4 direct account edges");
      List<Channel> pathChannels = findDirectedChannelPath(edges, "account:2001", "account:2005");
      check(pathChannels != null
          && pathChannels.equals(List.of(Channel.TRADE, Channel.MAIL, Channel.AUCTION, Channel.GUILD)),
          "4-hop laundering path TRADE->MAIL->AUCTION->GUILD fully connected across merged account_id");
    } finally {
      Files.deleteIfExists(dbFile);
    }
  }

  private static void testStaticZeroWriteSql() throws Exception {
    Path adapterSrc = Path.of("server-source/src/main/java/org/jfzr/forensics/L116LedgerReadOnlyAdapter.java");
    if (!Files.exists(adapterSrc)) {
      adapterSrc = Path.of("src/main/java/org/jfzr/forensics/L116LedgerReadOnlyAdapter.java");
    }
    Path folderSrc = adapterSrc.resolveSibling("L116EscrowHopFolder.java");
    check(Files.exists(adapterSrc), "Adapter source file found for static scan");
    String adapterCode = Files.readString(adapterSrc);
    check(!WRITE_SQL_PATTERN.matcher(adapterCode).find(),
        "L116LedgerReadOnlyAdapter.java contains 0 write SQL statements");
    if (Files.exists(folderSrc)) {
      String folderCode = Files.readString(folderSrc);
      check(!WRITE_SQL_PATTERN.matcher(folderCode).find(),
          "L116EscrowHopFolder.java contains 0 write SQL statements");
    }
  }

  private interface Seeder {
    void seed(Connection conn) throws SQLException;
  }

  private static Path createSeededDb(Seeder seeder) throws Exception {
    Path dbFile = Files.createTempFile("l116-test-", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + dbFile)) {
      installSchemas(conn);
      seeder.seed(conn);
    }
    return dbFile;
  }

  private static Connection openReadOnly(Path dbFile) throws SQLException {
    return DriverManager.getConnection("jdbc:sqlite:file:" + dbFile + "?mode=ro");
  }

  private static void installSchemas(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("PRAGMA foreign_keys = ON");
      st.execute("""
          CREATE TABLE IF NOT EXISTS game_character (
            id INTEGER PRIMARY KEY, name TEXT, account_id INTEGER NOT NULL,
            gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0
          )
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_ledger_tx (
            tx_id INTEGER PRIMARY KEY AUTOINCREMENT, timestamp_ms INTEGER NOT NULL,
            reason_opcode INTEGER NOT NULL CHECK(reason_opcode BETWEEN 1 AND 65535),
            request_key TEXT UNIQUE, UNIQUE(tx_id, timestamp_ms, reason_opcode)
          ) STRICT
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS economy_double_entry_journal (
            tx_id INTEGER NOT NULL, timestamp_ms INTEGER NOT NULL,
            source_account TEXT NOT NULL, sink_account TEXT NOT NULL,
            asset_type TEXT NOT NULL, item_uid INTEGER NOT NULL,
            delta_amount INTEGER NOT NULL, reason_opcode INTEGER NOT NULL,
            balance_after INTEGER NOT NULL, pair_no INTEGER NOT NULL,
            side INTEGER NOT NULL CHECK(side IN (-1,1) AND side * delta_amount > 0),
            PRIMARY KEY(tx_id, pair_no, side),
            FOREIGN KEY(tx_id, timestamp_ms, reason_opcode)
              REFERENCES economy_ledger_tx(tx_id, timestamp_ms, reason_opcode)
          ) STRICT, WITHOUT ROWID
          """);
      st.execute("""
          CREATE TABLE IF NOT EXISTS p12_market_deal_history (
            deal_id INTEGER PRIMARY KEY AUTOINCREMENT,
            channel TEXT NOT NULL, ref_id INTEGER NOT NULL, item_id TEXT NOT NULL,
            unit_price INTEGER NOT NULL, quantity INTEGER NOT NULL,
            seller_id INTEGER NOT NULL, buyer_id INTEGER NOT NULL, settled_at INTEGER NOT NULL
          )
          """);
    }
  }

  private static void insertChar(Connection conn, long id, String name, long accountId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO game_character(id, name, account_id) VALUES(?,?,?)")) {
      ps.setLong(1, id);
      ps.setString(2, name);
      ps.setLong(3, accountId);
      ps.executeUpdate();
    }
  }

  private static long insertTx(Connection conn, long tsMs, int opcode, String key) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "INSERT INTO economy_ledger_tx(timestamp_ms, reason_opcode, request_key) VALUES(?,?,?) RETURNING tx_id")) {
      ps.setLong(1, tsMs);
      ps.setInt(2, opcode);
      ps.setString(3, key);
      try (var rs = ps.executeQuery()) {
        rs.next();
        return rs.getLong(1);
      }
    }
  }

  private static void insertPair(
      Connection conn, long txId, long tsMs, String source, String sink, String asset,
      long itemUid, long amount, int opcode, int pairNo) throws SQLException {
    String sql = "INSERT INTO economy_double_entry_journal"
        + "(tx_id,timestamp_ms,source_account,sink_account,asset_type,item_uid,"
        + "delta_amount,reason_opcode,balance_after,pair_no,side) VALUES(?,?,?,?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int side : new int[] {-1, 1}) {
        ps.setLong(1, txId);
        ps.setLong(2, tsMs);
        ps.setString(3, source);
        ps.setString(4, sink);
        ps.setString(5, asset);
        ps.setLong(6, itemUid);
        ps.setLong(7, side * amount);
        ps.setInt(8, opcode);
        ps.setLong(9, Math.max(0L, side * amount));
        ps.setInt(10, pairNo);
        ps.setInt(11, side);
        ps.executeUpdate();
      }
    }
  }

  private static void insertDeal(
      Connection conn, String channel, long refId, String itemId, long unitPrice,
      int qty, long sellerId, long buyerId, long settledAt) throws SQLException {
    String sql = "INSERT INTO p12_market_deal_history"
        + "(channel,ref_id,item_id,unit_price,quantity,seller_id,buyer_id,settled_at)"
        + " VALUES(?,?,?,?,?,?,?,?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, channel);
      ps.setLong(2, refId);
      ps.setString(3, itemId);
      ps.setLong(4, unitPrice);
      ps.setInt(5, qty);
      ps.setLong(6, sellerId);
      ps.setLong(7, buyerId);
      ps.setLong(8, settledAt);
      ps.executeUpdate();
    }
  }

  private static boolean hasEdge(
      List<AccountTransferEdge> edges, String from, String to, Channel ch,
      String asset, long amount, long tsMs) {
    for (AccountTransferEdge e : edges) {
      if (e.fromNode().equals(from) && e.toNode().equals(to) && e.channel() == ch
          && e.assetType().equals(asset) && e.amount() == amount && e.timestampMs() == tsMs) {
        return true;
      }
    }
    return false;
  }

  private static AccountTransferEdge findEdge(
      List<AccountTransferEdge> edges, String from, String to, Channel ch, long amount) {
    for (AccountTransferEdge e : edges) {
      if (e.fromNode().equals(from) && e.toNode().equals(to) && e.channel() == ch && e.amount() == amount) {
        return e;
      }
    }
    return null;
  }

  private static List<Channel> findDirectedChannelPath(
      List<AccountTransferEdge> edges, String start, String target) {
    var adj = new HashMap<String, List<AccountTransferEdge>>();
    for (AccountTransferEdge e : edges) {
      adj.computeIfAbsent(e.fromNode(), k -> new java.util.ArrayList<>()).add(e);
    }
    var queue = new ArrayDeque<String>();
    var parentEdge = new HashMap<String, AccountTransferEdge>();
    var visited = new HashSet<String>();
    queue.add(start);
    visited.add(start);
    while (!queue.isEmpty()) {
      String cur = queue.poll();
      if (cur.equals(target)) {
        var path = new java.util.ArrayList<Channel>();
        String node = target;
        while (!node.equals(start)) {
          AccountTransferEdge edge = parentEdge.get(node);
          path.add(0, edge.channel());
          node = edge.fromNode();
        }
        return path;
      }
      for (AccountTransferEdge e : adj.getOrDefault(cur, List.of())) {
        if (visited.add(e.toNode())) {
          parentEdge.put(e.toNode(), e);
          queue.add(e.toNode());
        }
      }
    }
    return null;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
    checks++;
  }
}
