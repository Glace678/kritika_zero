// 【职责】实弹复现 L092 4x32=128 件1金币垃圾挂单遮蔽第129号极品拍品故障，并验证 L092 防护胶囊全面生效。
// 【上下游】在独立临时 SQLite 库中驱动 Phase9Auction/Phase9GameplayRouter 与 L092_PennyFloodAndWindowGuard。
// 【线程/不变量】隔离临时库并清理 EnchantService 默认库引用，不触碰正式库或存量业务代码。
// 【验证入口】编译 server-source 后以 java -cp ... org.jfzr.loadlab.L092_AuctionSniperBotWarfareTest 运行。
package org.jfzr.loadlab;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.economy.EnchantService;
import org.jfzr.feature.Phase9Auction;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.Decision;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.HistoryStats;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.MarketItem;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.PageResult;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.Policy;
import org.jfzr.redteam.guards.L092_PennyFloodAndWindowGuard.SearchQuery;

public final class L092_AuctionSniperBotWarfareTest_PR1252 {
  private static final long BASE_EPOCH_SEC = 1_740_000_000L;
  private static final String MYTH_ITEM = "Weapon_Myth_Snipe";
  private static final String JUNK_ITEM = "Weapon_Penny_Junk";
  private static int assertions;

  private L092_AuctionSniperBotWarfareTest_PR1252() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("L092 FAIL: " + msg);
    }
    assertions++;
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Packet signed(int opcode, byte[] payload) {
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header = new PacketWriter()
        .u16(FrameCodec.HEADER_LEN + body.length)
        .u16(FrameCodec.HASH_NETSTREAM)
        .u16(opcode);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    var shape = Phase9Wire.shapes().stream()
        .filter(s -> s.opcode() == opcode)
        .findFirst()
        .orElseThrow();
    return signed(opcode, Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields))));
  }

  private static String readWide(PacketReader reader) {
    int units = reader.u16();
    byte[] raw = reader.bytes((units - 1) * 2);
    check(reader.u16() == 0, "wide string null terminator");
    return new String(raw, StandardCharsets.UTF_16LE);
  }

  private static int decode004FCount(Packet reply) {
    check(reply != null && reply.opcode() == 0x004F, "expected 0x004F reply");
    PacketReader reader = new PacketReader(reply.body());
    check(reader.u32() == 0L, "0x004F status == 0");
    reader.u32(); // TotalPage
    check(reader.u16() == OpcodeHash.hash16("CurrentServerDate"), "CurrentServerDate tag");
    reader.u16();
    reader.u64();
    check(reader.u16() == OpcodeHash.hash16("Products"), "Products tag");
    reader.u16();
    return (int) reader.u32();
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    try (Connection conn = db.open()) {
      EnchantService.ensureSchema(conn);
    }
    exec(db, "CREATE TABLE IF NOT EXISTS ItemInfo ("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER,"
        + " Grade TEXT, BindType TEXT, InventoryTab TEXT)");
    exec(db, "INSERT INTO ItemInfo(row_id,Id,MarketCategory,ItemLevel,Grade,BindType,InventoryTab) VALUES "
        + "(100,'" + JUNK_ITEM + "','Weapon',10,'LOW','NONE','EQUIP_TAB'),"
        + "(101,'" + MYTH_ITEM + "','Weapon',70,'MYTH','NONE','EQUIP_TAB'),"
        + "(102,'Material_Cheap_Ore','Material',10,'LOW','NONE','MATERIAL_TAB')");
    exec(db, "CREATE TABLE IF NOT EXISTS character_inventory ("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + "slot_key INTEGER NOT NULL, slot_index INTEGER NOT NULL, item_serial INTEGER NOT NULL,"
        + "item_serial_hi INTEGER DEFAULT 0, item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0,"
        + "grade TEXT DEFAULT 'LOW', durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
        + "equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + "option_choice TEXT, expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");

    // Account 100: 4 bot characters sharing one account (proves per-character 32-slot bypass).
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES "
        + "(100,'bot_studio',''),(200,'myth_seller',''),(300,'myth_buyer','')");
    exec(db, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
        + "(1,100,0,'BotChar1',1,70,10000),"
        + "(2,100,1,'BotChar2',1,70,10000),"
        + "(3,100,2,'BotChar3',1,70,10000),"
        + "(4,100,3,'BotChar4',1,70,10000),"
        + "(5,200,0,'MythSeller',1,70,100000),"
        + "(6,300,0,'MythBuyer',1,70,1000000)");

    long serial = 50_000L;
    for (int botChar = 1; botChar <= 4; botChar++) {
      for (int slot = 0; slot < 32; slot++) {
        exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
            + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level) VALUES "
            + "(" + botChar + "," + (slot + 1) + "," + slot + "," + (serial++) + ",'"
            + JUNK_ITEM + "',100,'LOW',100.0,1,0,0,0)");
      }
    }
    exec(db, "INSERT INTO character_inventory(character_id,slot_key,slot_index,item_serial,"
        + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,option_choice) VALUES "
        + "(5,1,0,999001,'" + MYTH_ITEM + "',101,'MYTH',100.0,1,0,0,12,'AttackPower=320|CriticalRate=15.0')");
  }

  private static void verifyBaselineOcclusionAndGuardVisibility(Database db, Path dir, Clock clock)
      throws Exception {
    // 4 bots x 32 = 128 junk listings at 1 gold each.
    for (int botChar = 1; botChar <= 4; botChar++) {
      for (int slot = 0; slot < 32; slot++) {
        Phase9Auction.listItem(db, botChar, 0, slot, 1, 1L, 0L, 1, BASE_EPOCH_SEC);
      }
    }
    // Listing #129: legitimate MYTH weapon.
    Phase9Auction.Listing myth = Phase9Auction.listItem(
        db, 5L, 0, 0, 1, 500_000L, 0L, 1, BASE_EPOCH_SEC);
    check(myth.listingId() == 129L, "Myth weapon should be listing #129, got " + myth.listingId());

    // Baseline PROBE 2 via unmodified AuctionMarket (0x4498): LIMIT 128 hides listing #129.
    Phase9Endgame buyerGame = new Phase9Endgame(db, 6L, dir.toString(), clock);
    Packet baselineReq = wirePacket(0x4498, 24, 1, "Weapon", 5, 0, 0, 0, 0, MYTH_ITEM, 0, Map.of(), 0);
    Packet baselineReply = Phase9GameplayRouter.dispatch(buyerGame, baselineReq, null, 1, 1L);
    int baselineCount = decode004FCount(baselineReply);
    check(baselineCount == 0, "Baseline PROBE 2 must reproduce myth_visible=false, got " + baselineCount);

    // Guarded filter-before-paginate search: listing #129 is 100% visible.
    var guard = new L092_PennyFloodAndWindowGuard();
    try (Connection conn = db.open()) {
      SearchQuery exactQuery = new SearchQuery(24, 1, "Weapon", 5, 60, 70, 12, MYTH_ITEM, 0,
          Map.of("AttackPower", 300.0f), false);
      PageResult exactRes = guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, exactQuery);
      check(exactRes.rows().size() == 1 && exactRes.totalMatched() == 1,
          "Guarded exact search must find #129 Weapon_Myth_Snipe");
      MarketItem found = exactRes.rows().getFirst();
      check(MYTH_ITEM.equals(found.item()) && found.price() == 500_000L && found.enhanceLevel() == 12,
          "Found item metadata must match #129");

      SearchQuery containsQuery = new SearchQuery(24, 1, "Weapon", 0, 0, 0, 0, "Myth_Snipe", 1,
          Map.of(), true);
      PageResult containsRes = guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, containsQuery);
      check(containsRes.rows().size() == 1 && MYTH_ITEM.equals(containsRes.rows().getFirst().item()),
          "Guarded contains search must find #129 Weapon_Myth_Snipe");

      // Unfiltered category search still returns all 129 items paginated properly (24/page -> 6 pages).
      SearchQuery allWeapons = new SearchQuery(24, 6, "Weapon", 0, 0, 0, 0, "", 1, Map.of(), false);
      PageResult page6 = guard.queryUnoccludedFullListings(conn, false, 6L, BASE_EPOCH_SEC, allWeapons);
      check(page6.totalMatched() == 129 && page6.totalPages() == 6 && page6.rows().size() == 9,
          "All 129 items paginated cleanly without truncation");
    }
  }

  private static void verifyAccountQuotaAndPennyThrottling(Database db) throws Exception {
    var guard = new L092_PennyFloodAndWindowGuard();
    try (Connection conn = db.open()) {
      // Account 100 already has 128 active listings across chars 1..4 -> blocked on any alt.
      long activeCount = L092_PennyFloodAndWindowGuard.countAccountActiveListings(conn, 100L, BASE_EPOCH_SEC);
      check(activeCount == 128L, "Account 100 active listings across alts == 128, got " + activeCount);
      Decision quotaDenied = guard.checkAndRecordList(conn, 2L, 10_000L, BASE_EPOCH_SEC);
      check(!quotaDenied.allowed() && "ACCOUNT_QUOTA_EXCEEDED".equals(quotaDenied.reasonCode()),
          "Alt character on saturated account must be blocked by ACCOUNT_QUOTA_EXCEEDED");
    }

    // Penny flood list/cancel loop throttling on a fresh attacker account (accountId=900).
    long t = BASE_EPOCH_SEC;
    Decision p1 = guard.checkAndRecordList(900L, 0L, 1L, t);
    check(p1.allowed(), "First legitimate 1-gold listing must be allowed (no blanket ban)");
    Decision p2 = guard.checkAndRecordList(900L, 1L, 1L, t + 1L);
    check(!p2.allowed() && "PENNY_LIST_COOLDOWN".equals(p2.reasonCode()) && p2.retryAfterSec() == 9L,
        "Immediate second 1-gold listing must hit PENNY_LIST_COOLDOWN");

    Decision c1 = guard.checkAndRecordCancel(900L, 1L, t + 2L);
    check(c1.allowed(), "First 1-gold cancel allowed");
    Decision c2 = guard.checkAndRecordCancel(900L, 1L, t + 3L);
    check(!c2.allowed() && "PENNY_CANCEL_COOLDOWN".equals(c2.reasonCode()),
        "Rapid 1-gold cancel loop must hit PENNY_CANCEL_COOLDOWN");

    // Exhaust 4 penny ops in 60s window -> 5th op hits PENNY_RATE_LIMIT.
    check(guard.checkAndRecordList(900L, 1L, 1L, t + 12L).allowed(), "3rd penny op after cooldown");
    check(guard.checkAndRecordCancel(900L, 1L, t + 15L).allowed(), "4th penny op after cooldown");
    Decision rateDenied = guard.checkAndRecordList(900L, 1L, 1L, t + 30L);
    check(!rateDenied.allowed() && "PENNY_RATE_LIMIT".equals(rateDenied.reasonCode()),
        "5th penny op in 60s window must hit PENNY_RATE_LIMIT");
  }

  private static void verifyNormalPlayerAndHistoryStats(Database db) throws Exception {
    var guard = new L092_PennyFloodAndWindowGuard(
        new Policy(32, 100L, 10L, 10L, 60L, 4, 24, 12, 86_400L, 3L));
    // Normal player batch-lists 8 regular items and cancels 2 to reprice -> all allowed.
    for (int i = 0; i < 8; i++) {
      Decision d = guard.checkAndRecordList(500L, i, 25_000L + i * 1_000L, BASE_EPOCH_SEC + i);
      check(d.allowed(), "Normal player batch listing #" + i + " must pass");
    }
    check(guard.checkAndRecordCancel(500L, 25_000L, BASE_EPOCH_SEC + 10).allowed(),
        "Normal player reprice cancel #1 must pass");
    check(guard.checkAndRecordCancel(500L, 26_000L, BASE_EPOCH_SEC + 12).allowed(),
        "Normal player reprice cancel #2 must pass");
    // Normal player also lists 1 low-price material (1 gold) -> allowed.
    check(guard.checkAndRecordList(500L, 6L, 1L, BASE_EPOCH_SEC + 15).allowed(),
        "Normal player single 1-gold material listing must pass");

    // Cancel 4 bot listings in real SQLite and verify inspectHistory flags CANCELLED bloat.
    for (long listingId = 1L; listingId <= 4L; listingId++) {
      Phase9Auction.cancelListing(db, 1L, listingId, BASE_EPOCH_SEC + 20);
    }
    try (Connection conn = db.open()) {
      HistoryStats stats = guard.inspectHistory(conn, BASE_EPOCH_SEC + 30);
      check(stats.cancelledCount() == 4L && stats.activeCount() == 125L && stats.purgeRecommended(),
          "HistoryStats must report 4 CANCELLED rows and recommend purge when above threshold");
      HistoryStats aged = guard.inspectHistory(conn, BASE_EPOCH_SEC + 90_000L);
      check(aged.stalePurgeableCount() == 4L && aged.purgeRecommended(),
          "HistoryStats must detect 4 stale CANCELLED rows past retention cutoff");
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l092-warfare-test-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(BASE_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("l092.db").toString(), SoloBalance.from(props))) {
      seedDatabase(db);
      EnchantService.installDefaultDatabase(db);
      verifyBaselineOcclusionAndGuardVisibility(db, dir, clock);
      verifyAccountQuotaAndPennyThrottling(db);
      verifyNormalPlayerAndHistoryStats(db);
      System.out.println("PASS: L092_AuctionSniperBotWarfareTest (" + assertions + " assertions)");
    } finally {
      EnchantService.installDefaultDatabase(null);
    }
  }
}
