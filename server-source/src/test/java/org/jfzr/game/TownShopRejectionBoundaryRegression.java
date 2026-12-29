// 【模块职责】验证村庄商店入口捕获算术溢出与业务拒绝并返回 3695，同时保留直接调用与系统故障契约。
// 【上游入口与下游输出】经 GameHandler.onPacket 分发 0x2878/0xBE87，通过 EmbeddedChannel 与独立 SQLite 核验回包与回滚。
// 【线程模型与不变量】单线程独立临时库，不触碰生产库；业务拒绝与系统异常均须完整回滚钱包及库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留算术溢出、重复 UID 冲突、直接调用契约和系统异常重抛四类断言。
package org.jfzr.game;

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
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class TownShopRejectionBoundaryRegression {
  private static final String VENDOR = "Ep01VillageMerchant_Boundary";
  private static final String ITEM_OVERFLOW = "Boundary_Overflow_Mat";
  private static final String ITEM_NORMAL = "Boundary_Normal_Mat";
  private static final long INITIAL_GOLD = 50_000L;
  private static final int OFFER_OVERFLOW = 9001;
  private static final long OVERFLOW_UNIT_PRICE = (Long.MAX_VALUE / 2L) + 17L;

  private TownShopRejectionBoundaryRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("town-shop-rejection-boundary-");
    Path dbPath = work.resolve("fixture.sqlite");
    Path resourceRoot = Path.of("resource-minimal").toAbsolutePath().normalize();
    SoloBalance solo = SoloBalance.from(new Properties());
    need(solo.enabled(), "solo balance must be enabled for ledger identity checks");

    try (var db = new Database(dbPath.toString(), solo)) {
      seedDatabase(db);
      ServerConfig config = testConfig(dbPath, resourceRoot, solo);
      try (var ctx = new GameContext(config, db, WaveSpawner.prepareResourceRoot(resourceRoot.toString()))) {
        var handler = new GameHandler(ctx);
        var channel = new EmbeddedChannel();
        try {
          Session session = prepareSession(ctx, channel);
          verifySellMultiplyOverflow(db, handler, session, channel);
          verifySellAddOverflow(db, handler, session, channel);
          verifyBuyMultiplyOverflow(db, handler, session, channel);
          verifyPartialSellDuplicateUid(db, handler, session, channel);
          verifyDirectCallerContract(db);
          verifyUnexpectedDbFailureRethrows(ctx, db, handler, session, channel);
        } finally {
          channel.finishAndReleaseAll();
        }
      }
    } finally {
      deleteTree(work);
    }
    System.out.println("TownShopRejectionBoundaryRegression PASS");
  }

  private static ServerConfig testConfig(Path dbPath, Path resourceRoot, SoloBalance solo) {
    return new ServerConfig(
        "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), resourceRoot.toString(),
        ServerConfig.FrameMode.FRAMED, 4096, "test", "COMFORTABLE", "127.0.0.1", "WARN",
        false, 65389, false, false, "13", false, 1, 1, 1, 60, false, "", solo);
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS ShopInfo(row_id INTEGER PRIMARY KEY, IsCanonical INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS FixedNpcInfo("
          + "row_id INTEGER PRIMARY KEY, Id TEXT, Shop_table TEXT, Shop_row_id INTEGER)");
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
          + "Grade TEXT, ItemLevel INTEGER, CanSellTotheShop TEXT, MaxStackCount INTEGER)");
      sql.execute("CREATE TABLE IF NOT EXISTS character_inventory("
          + "id INTEGER PRIMARY KEY, character_id INTEGER, item_row_id INTEGER, item_id TEXT, "
          + "tab INTEGER NOT NULL DEFAULT 0, slot_key INTEGER, slot_index INTEGER, "
          + "item_serial INTEGER, item_serial_hi INTEGER DEFAULT 0, stack_count INTEGER, "
          + "grade TEXT, durability REAL, enhance_level INTEGER DEFAULT 0, "
          + "equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT, expire_time TEXT, "
          + "created_at INTEGER DEFAULT 0)");
      sql.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
          + "instance_id INTEGER, kind TEXT, status_key TEXT, value REAL, source TEXT)");
      sql.execute("CREATE TABLE IF NOT EXISTS solo_enhance_blessing("
          + "instance_id INTEGER, character_id INTEGER, misses INTEGER DEFAULT 0)");
      ensureColumn(connection, "game_character", "dia", "dia INTEGER NOT NULL DEFAULT 0");
      sql.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES(1, 1, 'F_WARRIOR')");
      sql.execute("INSERT INTO ShopInfo(row_id, IsCanonical) VALUES(10, 1)");
      sql.execute("INSERT INTO FixedNpcInfo(row_id, Id, Shop_table, Shop_row_id) "
          + "VALUES(1, '" + VENDOR + "', 'ShopInfo', 10)");
      sql.execute("INSERT INTO ItemInfo(row_id, Id, SellPrice, PriceCategory, Grade, ItemLevel, "
          + "CanSellTotheShop, MaxStackCount) VALUES"
          + "(101, '" + ITEM_OVERFLOW + "', " + OVERFLOW_UNIT_PRICE + ", 'NORMAL', 'COMMON', 1, 'true', 99),"
          + "(102, '" + ITEM_NORMAL + "', 100, 'NORMAL', 'COMMON', 1, 'true', 99)");
      sql.execute("INSERT INTO SellItem(row_id, RowKind, Shop_row_id, Id, OutputItemId, "
          + "Price_Gold, OutputItemStackCount) VALUES"
          + "(1, 'GOODS', 10, '" + OFFER_OVERFLOW + "', '" + ITEM_NORMAL + "', "
          + OVERFLOW_UNIT_PRICE + ", 1)");
      sql.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'shop-boundary', '')");
      sql.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level, gold, dia) "
          + "VALUES(1, 1, 0, 'ShopGuard', 1, 70, " + INITIAL_GOLD + ", 0)");
      sql.execute("INSERT INTO character_inventory(id, character_id, item_row_id, item_id, tab, "
          + "slot_key, slot_index, item_serial, item_serial_hi, stack_count, grade, durability, "
          + "enhance_level, equipped) VALUES"
          + "(1, 1, 101, '" + ITEM_OVERFLOW + "', 3, 196608, 0, 1001, 1, 5, 'COMMON', 100.0, 0, 0),"
          + "(2, 1, 102, '" + ITEM_NORMAL + "', 3, 196609, 1, 2002, 1, 5, 'COMMON', 100.0, 0, 0),"
          + "(3, 1, 102, '" + ITEM_NORMAL + "', 3, 196610, 2, 2002, 1, 1, 'COMMON', 100.0, 0, 0),"
          + "(4, 1, 102, '" + ITEM_NORMAL + "', 3, 196611, 3, 3003, 1, 4, 'COMMON', 100.0, 0, 0)");
    }
  }

  private static void ensureColumn(
      Connection connection, String table, String column, String declaration) throws SQLException {
    try (var query = connection.prepareStatement(
            "SELECT count(*) FROM pragma_table_info('" + table + "') WHERE name=?")) {
      query.setString(1, column);
      try (var rows = query.executeQuery()) {
        if (rows.next() && rows.getInt(1) == 0) {
          try (var alter = connection.createStatement()) {
            alter.execute("ALTER TABLE " + table + " ADD COLUMN " + declaration);
          }
        }
      }
    }
  }

  private static Session prepareSession(GameContext ctx, EmbeddedChannel channel) {
    var role = ctx.characters().findByLoginAndName("shop-boundary", "ShopGuard");
    need(role != null, "seeded character missing");
    var session = new Session("shop-rejection-test", channel, Stage.GAME);
    session.account("shop-boundary");
    session.accountId(role.accountId());
    session.selectCharacter(role);
    session.playerSerial(1);
    session.villageEntry(true);
    session.combatPlayerHp(100);
    session.questNpc(1, VENDOR);
    need(VENDOR.equals(session.visibleNpc(ItemHash.of(VENDOR))), "visible vendor not registered");
    return session;
  }

  private static void verifySellMultiplyOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, sellPacket(3, 0, 2));
    assertSingleRejection(drain(channel), "sell multiply overflow");
    need(before.equals(snapshot(db)), "sell multiply overflow mutated wallet or inventory");
  }

  private static void verifySellAddOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    updateGold(db, Long.MAX_VALUE - 50L);
    try {
      String before = snapshot(db);
      handler.onPacket(session, sellPacket(3, 3, 1));
      assertSingleRejection(drain(channel), "sell add overflow");
      need(before.equals(snapshot(db)), "sell add overflow mutated wallet or inventory");
    } finally {
      updateGold(db, INITIAL_GOLD);
    }
  }

  private static void verifyBuyMultiplyOverflow(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, buyPacket(OFFER_OVERFLOW, 2));
    assertSingleRejection(drain(channel), "buy multiply overflow");
    need(before.equals(snapshot(db)), "buy multiply overflow mutated wallet or inventory");
  }

  private static void verifyPartialSellDuplicateUid(
      Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    String before = snapshot(db);
    handler.onPacket(session, sellPacket(3, 1, 2));
    assertSingleRejection(drain(channel), "partial sell duplicate UID");
    need(before.equals(snapshot(db)), "partial sell duplicate UID mutated wallet or inventory");
  }

  private static void verifyDirectCallerContract(Database db) throws Exception {
    expectDirectFailure(ArithmeticException.class,
        () -> TownShopSync.sell(db, 1, VENDOR, 3, 0, 2), "direct sell arithmetic overflow");
    expectDirectFailure(BusinessRejectionException.class,
        () -> TownShopSync.sell(db, 1, VENDOR, 3, 1, 2), "direct sell duplicate UID");
  }

  private static void verifyUnexpectedDbFailureRethrows(
      GameContext ctx, Database db, GameHandler handler, Session session, EmbeddedChannel channel) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TRIGGER abort_shop_sale BEFORE INSERT ON track2_merchant_sale "
          + "BEGIN SELECT RAISE(ABORT, 'simulated-storage-fault'); END");
    }
    String before = snapshot(db);
    try {
      Throwable cause = null;
      try {
        TownShopSync.handle(ctx, session, sellPacket(3, 3, 1));
      } catch (IllegalStateException expected) {
        cause = expected.getCause();
      }
      need(cause instanceof SQLException && String.valueOf(cause.getMessage()).contains("simulated-storage-fault"),
          "unexpected SQLException must still rethrow as IllegalStateException, got cause=" + cause);
      need(drain(channel).isEmpty(), "unexpected SQLException must not send 3695 rejection");
      need(before.equals(snapshot(db)), "unexpected SQLException must roll back inventory and wallet");
      handler.onPacket(session, sellPacket(3, 3, 1));
      need(drain(channel).isEmpty(), "GameHandler isolation must not send 3695 on unexpected SQLException");
      need(before.equals(snapshot(db)), "GameHandler isolation must keep inventory and wallet rolled back");
    } finally {
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DROP TRIGGER IF EXISTS abort_shop_sale");
      }
    }
  }

  private static Packet sellPacket(int tab, int slot, int count) {
    return new Packet(0xBE87,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u32(tab).u32(slot).u32(count).toByteArray());
  }

  private static Packet buyPacket(int offerId, int quantity) {
    return new Packet(0x2878,
        new PacketWriter().u32(ItemHash.of(VENDOR)).u16(offerId).u16(quantity).u32(0).toByteArray());
  }

  private static void updateGold(Database db, long gold) throws SQLException {
    try (var connection = db.open();
        var update = connection.prepareStatement("UPDATE game_character SET gold=? WHERE id=1")) {
      update.setLong(1, gold);
      need(update.executeUpdate() == 1, "wallet update failed");
    }
  }

  private static String snapshot(Database db) throws SQLException {
    var out = new StringBuilder();
    try (var connection = db.open(); var sql = connection.createStatement()) {
      try (var wallet = sql.executeQuery("SELECT gold, dia FROM game_character WHERE id=1")) {
        need(wallet.next(), "wallet row missing");
        out.append("gold=").append(wallet.getLong(1)).append(",dia=").append(wallet.getLong(2));
      }
      try (var items = sql.executeQuery(
          "SELECT id, item_id, tab, slot_index, item_serial, item_serial_hi, stack_count "
              + "FROM character_inventory WHERE character_id=1 ORDER BY id")) {
        while (items.next()) {
          out.append('|').append(items.getLong(1)).append(':').append(items.getString(2))
              .append(':').append(items.getInt(3)).append(':').append(items.getInt(4))
              .append(':').append(items.getLong(5)).append(':').append(items.getLong(6))
              .append(':').append(items.getInt(7));
        }
      }
    }
    return out.toString();
  }

  private static void assertSingleRejection(List<Packet> packets, String label) {
    need(packets.size() == 1 && packets.get(0).opcode() == 3695,
        label + ": expected exactly 1 opcode=3695 packet, got " + packets.size());
  }

  private static List<Packet> drain(EmbeddedChannel channel) {
    var result = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int length = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int opcode = data.readUnsignedShortLE();
        need(length == data.readableBytes() + FrameCodec.HEADER_LEN, "frame length mismatch");
        byte[] body = new byte[data.readableBytes()];
        data.readBytes(body);
        result.add(new Packet(opcode, body));
      } finally {
        data.release();
      }
    }
    return result;
  }

  @FunctionalInterface
  private interface ThrowingCall {
    void run() throws Exception;
  }

  private static void expectDirectFailure(
      Class<? extends Throwable> expectedType, ThrowingCall call, String label) throws Exception {
    try {
      call.run();
    } catch (Throwable failure) {
      if (expectedType.isInstance(failure)) {
        return;
      }
      throw new AssertionError(label + ": expected " + expectedType.getName() + ", got " + failure, failure);
    }
    throw new AssertionError(label + ": expected " + expectedType.getName() + " but succeeded");
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
