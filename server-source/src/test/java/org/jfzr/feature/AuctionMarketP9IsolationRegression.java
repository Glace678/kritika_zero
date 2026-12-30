// 【职责】回归验证在线拍卖行彻底隔离 p9_market 离线商品且拒绝在线购买无提取入口的订单。
// 【上下游】在临时 SQLite 库中驱动 AuctionMarket、Phase9GameplayRouter、Phase9Expansion 与 Phase9Offline。
// 【不变量】在线列表仅含玩家托管商品；在线 0x3356 正数 OID 扣金为 0 且 p9_goods 零新增；离线路径兼容不变。
// 【修改指南】变更 AuctionMarket 或 Phase9MarketActivities 后运行 python3 server-source/build.py 与本回归类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class AuctionMarketP9IsolationRegression {
  private static final long FIXED_EPOCH_SEC = 1_740_000_000L;
  private static int assertions;

  private AuctionMarketP9IsolationRegression() {}

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static Phase9Wire.Request requestOf(int opcode, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == opcode)
            .findFirst()
            .orElseThrow();
    return new Phase9Wire.Request(shape, List.of(fields));
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    byte[] payload = Phase9Wire.encode(requestOf(opcode, fields));
    byte[] body = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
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

  private static long statusAt(Packet reply, int offset) {
    PacketReader reader = new PacketReader(reply.body());
    if (offset > 0) {
      reader.bytes(offset);
    }
    return reader.u32();
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    Phase9Auction.installSchema(db);
    exec(db, "INSERT INTO account(id,login,password_hash) VALUES (1,'seller',''),(2,'buyer','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SellerOne',1,70,1000),(2,2,0,'BuyerOne',2,70,5000)");
    exec(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo ("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, MarketCategory TEXT, ItemLevel INTEGER, Grade TEXT)");
    exec(
        db,
        "INSERT INTO ItemInfo(Id,MarketCategory,ItemLevel,Grade) VALUES "
            + "('Material_Ore','Material',10,'LOW'),"
            + "('Material_BotHerb','Material',15,'HIGH'),"
            + "('Equip_Sword','Weapon',60,'RARE')");
    long expires = FIXED_EPOCH_SEC + 3600L;
    exec(
        db,
        "INSERT INTO p9_trades(oid,owner,item,qty,price,expires) VALUES "
            + "(1,1,'Material_Ore',5,100,"
            + expires
            + ")");
    exec(
        db,
        "INSERT INTO auction_listings(listing_id,seller_id,item_uid,origin_uid,item_id,item_row_id,"
            + "category,grade,durability,item_level,stack_count,enhance_level,tab,origin_slot,"
            + "buyout_price,start_bid,current_bid,current_bidder_id,fee_bps,created_at,expires_at,"
            + "status) VALUES "
            + "(7,1,9001,9001,'Equip_Sword',3,'Weapon','RARE',100.0,60,1,0,0,0,800,800,0,0,500,"
            + FIXED_EPOCH_SEC
            + ","
            + expires
            + ",'ACTIVE')");
    long epoch = FIXED_EPOCH_SEC / 1800L;
    exec(
        db,
        "INSERT INTO p9_market(oid,epoch,item,price,stock) VALUES "
            + "(101,"
            + epoch
            + ",'Material_BotHerb',50,5)");
  }

  private static void verifyOnlineListIsolation(Phase9Endgame buyerGame) throws Exception {
    var searchReq = requestOf(0x4498, 24, 1, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0);
    Phase9Auction.View view = new AuctionMarket(buyerGame).lookup(searchReq);
    check(view.rows().size() == 2, "online list returns only real p9_trades and auction_listings");
    check(
        view.rows().stream().noneMatch(p -> p.id() > 0 || "P9".equals(p.seller())
            || "Material_BotHerb".equals(p.item())),
        "online list never exposes p9_market items");
    check(
        view.rows().stream().anyMatch(p -> p.id() == -1L && "Material_Ore".equals(p.item())),
        "online list still includes real p9_trades listing");
    check(
        view.rows().stream()
            .anyMatch(
                p -> p.id() == -AuctionMarket.FULL_LISTING_OFFSET - 7L
                    && "Equip_Sword".equals(p.item())),
        "online list still includes real auction_listings item");

    Packet statsBot =
        Phase9GameplayRouter.dispatch(buyerGame, wirePacket(0xB1CA, 101), null, 2, 10L);
    check(
        statsBot != null && statsBot.opcode() == 0x2FAA && statusAt(statsBot, 8) == 1L,
        "0xB1CA rejects p9_market positive OID");
  }

  private static void verifyOnlinePurchaseRejected(Database db, Phase9Endgame buyerGame)
      throws Exception {
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    Packet reply =
        Phase9GameplayRouter.dispatch(buyerGame, wirePacket(0x3356, 101L, 2), null, 2, 11L);
    check(
        reply != null && reply.opcode() == 0x5380 && statusAt(reply, 0) == 1L,
        "online 0x3356 rejects positive p9_market OID with explicit error code");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBefore,
        "online 0x3356 rejection deducts zero gold");
    check(
        scalar(db, "SELECT count(*) FROM p9_goods WHERE owner=2") == 0L,
        "online 0x3356 rejection inserts zero p9_goods rows");
    check(
        scalar(db, "SELECT count(*) FROM p9_orders WHERE owner=2") == 0L,
        "online 0x3356 rejection inserts zero p9_orders rows");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=101") == 5L,
        "online 0x3356 rejection leaves p9_market stock intact");
    check(
        scalar(db, "SELECT denied FROM p9_wire_statistics WHERE owner=2 AND op=?", 0x3356) == 1L,
        "online 0x3356 rejection increments denied telemetry");

    boolean threwBusinessRejection = false;
    try {
      new Phase9Expansion(buyerGame).execute(requestOf(0x3356, 101L, 1), null, 2, 12L);
    } catch (BusinessRejectionException expected) {
      threwBusinessRejection = true;
    }
    check(threwBusinessRejection, "direct Phase9Expansion.execute throws BusinessRejectionException");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBefore,
        "direct Phase9Expansion.execute rejection deducts zero gold");
    check(
        scalar(db, "SELECT count(*) FROM p9_goods WHERE owner=2") == 0L,
        "direct Phase9Expansion.execute rejection inserts zero p9_goods rows");
  }

  private static void verifyOfflineCompatibility(Database db, Phase9Endgame buyerGame)
      throws Exception {
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=2");
    UUID offlineNonce = UUID.randomUUID();
    Phase9Offline.dispatch(
        buyerGame, new String[] {"p9", "buy", "101", "2", offlineNonce.toString()});
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == goldBefore - 100L,
        "Phase9Offline buy still deducts gold for offline flow");
    check(
        buyerGame.count("Material_BotHerb") == 2,
        "Phase9Offline buy still credits p9_goods for offline redeem");
    check(
        scalar(db, "SELECT stock FROM p9_market WHERE oid=101") == 3L,
        "Phase9Offline buy still decrements p9_market stock");

    buyerGame.buy(101L, 1, UUID.randomUUID());
    check(buyerGame.count("Material_BotHerb") == 3, "direct Phase9Endgame.buy remains compatible");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-market-isolation-reg-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    Clock clock = Clock.fixed(Instant.ofEpochSecond(FIXED_EPOCH_SEC), ZoneOffset.UTC);
    try (Database db = new Database(dir.resolve("reg.db").toString(), SoloBalance.from(props))) {
      seed(db);
      Phase9Endgame buyerGame = new Phase9Endgame(db, 2L, dir.toString(), clock);
      verifyOnlineListIsolation(buyerGame);
      verifyOnlinePurchaseRejected(db, buyerGame);
      verifyOfflineCompatibility(db, buyerGame);
    }
    System.out.println("PASS: AuctionMarketP9IsolationRegression assertions=" + assertions);
  }
}
