// 【模块职责】为 L066 商店模糊并发靶场提供隔离 SQLite 夹具、在线会话工厂、协议发包与复式账本核验工具。
// 【上游入口与下游输出】供 L066_ShopBuyBackSellFuzzTest 调用，封装临时库初始化、清理与核心不变量断言。
// 【线程模型与不变量】所有测试均在 /tmp 独立目录运行，不触碰生产库；close() 负责释放资源与清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持与真实 TownShopSync/BuyBackService 表结构一致，避免跳过真实校验。

package org.jfzr.redteam.fuzz;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

final class L066_ShopFuzzFixture implements AutoCloseable {
  static final String VENDOR = "Ep01VillageMerchant_L066";
  static final String OTHER_VENDOR = "Ep01VillageMerchant_Other";
  static final long INITIAL_GOLD = 20_000_000L;

  static final int OFFER_MAT_A = 9101; // buy 200, sell 100
  static final int OFFER_MAT_B = 9102; // buy 500, sell 250
  static final int OFFER_OVERFLOW_32 = 9103; // price 1_000_000
  static final int OFFER_OVERFLOW_INT_MAX = 9104; // price Integer.MAX_VALUE
  static final int OFFER_OVERFLOW_LONG_HALF = 9105; // price Long.MAX_VALUE / 2 + 17
  static final int OFFER_OVERFLOW_LONG_MAX = 9106; // price Long.MAX_VALUE

  static final String ITEM_MAT_A = "L066_Mat_A";
  static final String ITEM_MAT_B = "L066_Mat_B";
  static final String ITEM_OVERFLOW_32 = "L066_Overflow_32";
  static final String ITEM_OVERFLOW_LONG = "L066_Overflow_Long";
  static final String ITEM_QUEST = "L066_Quest_Key";
  static final String ITEM_NOSELL_N = "L066_NoSell_N";
  static final String ITEM_NOSELL_SPACED = "L066_NoSell_Spaced";
  static final String ITEM_NOSELL_FALSE = "L066_NoSell_False";
  static final String ITEM_NOSELL_ZERO = "L066_NoSell_Zero";
  static final String ITEM_EQUIP = "L066_Equip_Blade";

  final Path workDir;
  final Path dbPath;
  final Database db;
  final GameContext ctx;
  final GameHandler handler;
  final EmbeddedChannel channelA;
  final Session sessionA;

  L066_ShopFuzzFixture() throws Exception {
    Path shm = Path.of("/dev/shm");
    this.workDir =
        (Files.isDirectory(shm) && Files.isWritable(shm))
            ? Files.createTempDirectory(shm, "l066-shop-fuzz-")
            : Files.createTempDirectory("l066-shop-fuzz-");
    this.dbPath = workDir.resolve("l066_fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = SoloBalance.from(new Properties());
    need(solo.enabled(), "SoloBalance must be enabled");
    this.db = new Database(dbPath.toString(), solo);
    seedSchemaAndCatalog(this.db);
    ServerConfig config = buildConfig(dbPath, resourceRoot, solo);
    var ctor = GameContext.class.getDeclaredConstructor(
        ServerConfig.class, Database.class, WaveSpawner.View.class);
    ctor.setAccessible(true);
    this.ctx = ctor.newInstance(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()));
    this.handler = new GameHandler(ctx);
    this.channelA = new EmbeddedChannel();
    this.sessionA = createSession(ctx, channelA, "l066-alice", "L066Alice", 1);
  }

  private static ServerConfig buildConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39238, 39236, 39235, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, String login, String roleName, int playerSerial) {
    var role = ctx.characters().findByLoginAndName(login, roleName);
    need(role != null, "missing seeded character: " + roleName);
    var session = new Session("l066-" + roleName, channel, Stage.GAME);
    session.account(login);
    session.accountId(role.accountId());
    ctx.sessions().claimAccountOwnership(session);
    session.selectCharacter(role);
    session.playerSerial(playerSerial);
    session.villageEntry(true);
    session.combatPlayerHp(100.0);
    session.questNpc(1, VENDOR);
    session.questNpc(2, OTHER_VENDOR);
    return session;
  }

  private static void seedSchemaAndCatalog(Database db) throws Exception {
    db.applySchema();
    try (var conn = db.open(); var sql = conn.createStatement()) {
      createBaseTables(sql);
      ensureColumn(conn, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      seedReferenceRows(sql);
      seedItemsAndOffers(sql);
      seedCharacters(sql);
    }
  }

  private static void createBaseTables(java.sql.Statement sql) throws SQLException {
    sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS SellItem("
        + "row_id INTEGER PRIMARY KEY, RowKind TEXT, Shop_row_id INTEGER, Id TEXT, "
        + "SellItemRef_row_id INTEGER, OutputItemId TEXT, Price_Gold INTEGER, "
        + "OutputItemStackCount INTEGER, RequiredLevelRange TEXT, "
        + "RequiredTierAttackPowerRange TEXT, VisibleClassType TEXT, "
        + "RegisterTime TEXT, UnRegisterTime TEXT, RequiredGuildLevelRange TEXT, "
        + "RequiredKirenosLevel INTEGER, Price_FriendPoint INTEGER, Price_GuildCoin INTEGER, "
        + "Price_ImprintingCoin INTEGER, Price_WarPoint INTEGER, Price_MemberSiegeCoin INTEGER, "
        + "Price_DestinyPoint INTEGER, Price_MentorPoint INTEGER, Price_MenteePoint INTEGER, "
        + "Price_Mileage INTEGER)");
    sql.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, SellPrice INTEGER, PriceCategory TEXT, "
        + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER, "
        + "InventoryTab TEXT DEFAULT 'MATERIAL', MaxPossessionLimit INTEGER DEFAULT 0, "
        + "EquipInfo_MaxDurability REAL DEFAULT 100.0, EquipInfo_EquipPart TEXT DEFAULT 'NONE', "
        + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT DEFAULT '', "
        + "EquipInfo_Status_value TEXT DEFAULT '')");
    sql.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL DEFAULT 0.0)");
    sql.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map("
        + "tab_value INTEGER PRIMARY KEY, scope TEXT NOT NULL, code TEXT NOT NULL, name_cn TEXT NOT NULL, evidence TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
        + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory_expansion("
        + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0, "
        + "updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
    sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
        + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
        + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
        + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
        + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, created_at INTEGER DEFAULT 0)");
    sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
        + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
    sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
        + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
  }

  private static void seedReferenceRows(java.sql.Statement sql) throws SQLException {
    sql.execute("INSERT OR IGNORE INTO inventory_tab_map VALUES"
        + "(0,'ROLE','EQUIP','装备',''),(1,'ROLE','CONSUME','消耗',''),"
        + "(3,'ROLE','MATERIAL','材料',''),(4,'ROLE','QUEST_TAB','任务','')");
    sql.execute("INSERT INTO InventoryExtendLevelInfo VALUES(1,64,0,'GeneralInfo_CN.xml')");
    sql.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
    sql.execute("INSERT INTO ShopInfo(row_id, IsCanonical) VALUES(10, 1),(11, 1)");
    sql.execute("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) VALUES"
        + "(1, '" + VENDOR + "', 'ShopInfo', 10),"
        + "(2, '" + OTHER_VENDOR + "', 'ShopInfo', 11)");
  }

  private static void seedItemsAndOffers(java.sql.Statement sql) throws SQLException {
    long longHalf = (Long.MAX_VALUE / 2L) + 17L;
    sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
        + "CanSellTotheShop, MaxStackCount, InventoryTab) VALUES"
        + "(201, '" + ITEM_MAT_A + "', 100, 'NORMAL', 'COMMON', 1, 'true', 99, 'MATERIAL'),"
        + "(202, '" + ITEM_MAT_B + "', 250, 'NORMAL', 'COMMON', 1, 'true', 99, 'MATERIAL'),"
        + "(203, '" + ITEM_OVERFLOW_32 + "', 1000000, 'NORMAL', 'COMMON', 1, 'true', 5000, 'MATERIAL'),"
        + "(204, '" + ITEM_OVERFLOW_LONG + "', " + longHalf + ", 'NORMAL', 'COMMON', 1, 'true', 99, 'MATERIAL'),"
        + "(205, '" + ITEM_QUEST + "', 0, 'NORMAL', 'COMMON', 1, 'false', 10, 'QUEST_TAB'),"
        + "(206, '" + ITEM_NOSELL_N + "', 100, 'NORMAL', 'COMMON', 1, 'n', 99, 'MATERIAL'),"
        + "(207, '" + ITEM_NOSELL_SPACED + "', 100, 'NORMAL', 'COMMON', 1, ' N ', 99, 'MATERIAL'),"
        + "(208, '" + ITEM_NOSELL_FALSE + "', 100, 'NORMAL', 'COMMON', 1, 'false', 99, 'MATERIAL'),"
        + "(209, '" + ITEM_NOSELL_ZERO + "', 100, 'NORMAL', 'COMMON', 1, '0', 99, 'MATERIAL'),"
        + "(210, '" + ITEM_EQUIP + "', 300, 'EQUIPMENT', 'RARE', 10, 'true', 1, 'EQUIP')");
    sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
        + "Price_Gold, OutputItemStackCount) VALUES"
        + "(1, 'GOODS', 10, '" + OFFER_MAT_A + "', '" + ITEM_MAT_A + "', 200, 1),"
        + "(2, 'GOODS', 10, '" + OFFER_MAT_B + "', '" + ITEM_MAT_B + "', 500, 1),"
        + "(3, 'GOODS', 10, '" + OFFER_OVERFLOW_32 + "', '" + ITEM_MAT_A + "', 1000000, 1),"
        + "(4, 'GOODS', 10, '" + OFFER_OVERFLOW_INT_MAX + "', '" + ITEM_MAT_A + "', " + Integer.MAX_VALUE + ", 1),"
        + "(5, 'GOODS', 10, '" + OFFER_OVERFLOW_LONG_HALF + "', '" + ITEM_MAT_A + "', " + longHalf + ", 1)");
  }

  private static void seedCharacters(java.sql.Statement sql) throws SQLException {
    sql.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l066-alice', ''),(2, 'l066-bob', '')");
    sql.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) VALUES"
        + "(1, 1, 0, 'L066Alice', 1, 70, " + INITIAL_GOLD + ", 0),"
        + "(2, 2, 0, 'L066Bob', 1, 70, " + INITIAL_GOLD + ", 0)");
  }

  private static void ensureColumn(
      Connection conn, String table, String column, String declaration) throws SQLException {
    try (var q = conn.prepareStatement("SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      q.setString(1, column);
      try (var rows = q.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          try (var alter = conn.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  void insertItem(
      long id, long charId, int itemRowId, String itemId, int tab, int slot,
      long serialLo, int stack, int equipped, String expireTime) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement(
            "INSERT INTO character_inventory(id,character_id,item_row_id,item_id,tab,slot_key,"
                + "slot_index,item_serial,item_serial_hi,stack_count,grade,durability,enhance_level,"
                + "equipped,expire_time) VALUES(?,?,?,?,?,?,?,?,?,?,'COMMON',100.0,0,?,?)")) {
      ps.setLong(1, id);
      ps.setLong(2, charId);
      ps.setInt(3, itemRowId);
      ps.setString(4, itemId);
      ps.setInt(5, tab);
      ps.setInt(6, (tab << 16) | slot);
      ps.setInt(7, slot);
      ps.setLong(8, serialLo);
      ps.setLong(9, 1L);
      ps.setInt(10, stack);
      ps.setInt(11, equipped);
      ps.setString(12, expireTime);
      ps.executeUpdate();
    }
  }

  void clearInventoryAndSales(long charId) throws SQLException {
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("DELETE FROM character_inventory WHERE character_id=" + charId);
      st.execute("DELETE FROM track2_merchant_sale WHERE owner=" + charId);
    }
  }

  void setGold(long charId, long gold) throws SQLException {
    try (var conn = db.open();
        var ps = conn.prepareStatement("UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setLong(2, charId);
      need(ps.executeUpdate() == 1, "failed to set gold");
    }
  }

  long gold(long charId) throws SQLException {
    return scalar("SELECT gold FROM game_character WHERE id=" + charId);
  }

  long totalStack(long charId) throws SQLException {
    return scalar("SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId);
  }

  long[] readFuzzInvariants(Connection readConn, long charId) throws SQLException {
    String sql =
        "SELECT (SELECT gold FROM game_character WHERE id=" + charId + "), "
            + "(SELECT COALESCE(SUM(stack_count),0) FROM character_inventory WHERE character_id=" + charId + "), "
            + "(SELECT count(*) FROM track2_merchant_sale WHERE owner=" + charId + ")";
    try (var st = readConn.createStatement(); var rs = st.executeQuery(sql)) {
      need(rs.next(), "invariant query returned empty");
      return new long[] {rs.getLong(1), rs.getLong(2), rs.getLong(3)};
    }
  }

  long scalar(String sql) throws SQLException {
    try (var conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  long txCount(int opcode) throws SQLException {
    if (scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_ledger_tx'") == 0L) {
      return 0L;
    }
    return scalar("SELECT count(*) FROM economy_ledger_tx WHERE reason_opcode=" + opcode);
  }

  void assertBalancedJournal() throws SQLException {
    if (scalar("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='economy_double_entry_journal'") == 0L) {
      return;
    }
    long unbalanced = scalar("""
        SELECT count(*) FROM (
          SELECT tx_id, pair_no FROM economy_double_entry_journal
          GROUP BY tx_id, pair_no
          HAVING count(*)<>2 OR sum(delta_amount)<>0 OR sum(side)<>0
            OR count(DISTINCT asset_type)<>1 OR count(DISTINCT item_uid)<>1
            OR count(DISTINCT source_account)<>1 OR count(DISTINCT sink_account)<>1
        )""");
    need(unbalanced == 0L, "unbalanced double-entry journal pairs: " + unbalanced);
  }

  String snapshot(long charId) throws SQLException {
    var sb = new StringBuilder();
    try (var conn = db.open(); var st = conn.createStatement()) {
      try (var rs = st.executeQuery("SELECT gold, dia FROM game_character WHERE id=" + charId)) {
        need(rs.next(), "missing character row");
        sb.append("g=").append(rs.getLong(1)).append(",d=").append(rs.getLong(2));
      }
      try (var rs = st.executeQuery(
          "SELECT id,item_id,tab,slot_index,stack_count,equipped FROM character_inventory "
              + "WHERE character_id=" + charId + " ORDER BY id")) {
        while (rs.next()) {
          sb.append('|').append(rs.getLong(1)).append(':').append(rs.getString(2))
              .append(':').append(rs.getInt(3)).append(':').append(rs.getInt(4))
              .append(':').append(rs.getInt(5)).append(':').append(rs.getInt(6));
        }
      }
    }
    return sb.toString();
  }

  static Packet buyPacket(int offerId, int qty) {
    return new Packet(0x2878,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u16(offerId).u16(qty).u32(0).toByteArray());
  }

  static Packet sellPacket(int tab, int slot, int qty) {
    return new Packet(0xBE87,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u32(tab).u32(slot).u32(qty).toByteArray());
  }

  List<Packet> drainA() {
    var out = new ArrayList<Packet>();
    for (ByteBuf buf = channelA.readOutbound(); buf != null; buf = channelA.readOutbound()) {
      try {
        int len = buf.readUnsignedShortLE();
        buf.readUnsignedShortLE();
        int op = buf.readUnsignedShortLE();
        need(len == buf.readableBytes() + FrameCodec.HEADER_LEN, "frame length mismatch");
        byte[] body = new byte[buf.readableBytes()];
        buf.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        buf.release();
      }
    }
    return out;
  }

  static void assertRejectedPacket(List<Packet> packets, String label) {
    need(packets.size() == 1 && packets.get(0).opcode() == 3695,
        label + ": expected single opcode 3695, got " + packets.size());
  }

  static void need(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  @Override
  public void close() throws Exception {
    try {
      channelA.finishAndReleaseAll();
    } finally {
      try {
        ctx.close();
      } finally {
        P12EconomyService.clearArbitrageCache(db);
        db.close();
        if (Files.exists(workDir)) {
          try (var walk = Files.walk(workDir)) {
            for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
              Files.deleteIfExists(p);
            }
          }
        }
      }
    }
  }
}
