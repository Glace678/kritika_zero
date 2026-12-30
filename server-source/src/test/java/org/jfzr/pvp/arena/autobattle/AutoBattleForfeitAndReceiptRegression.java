/* 【模块职责】验证自走棋单边锁卡断线判负与房主待领战报覆写保护。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 与 onDisconnect 并断言落库状态。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 AutoBattleRooms 断线、离房或回执领取逻辑后运行本类 main。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class AutoBattleForfeitAndReceiptRegression {
  private static final int POSITIONED = 0x2EC2;
  private static final int S2C_END_BATTLE = 0x29F0;
  private static final int S2C_GOLD_SYNC = 9317;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";

  private AutoBattleForfeitAndReceiptRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("autobattle-forfeit-receipt-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyAsymmetricLockDisconnectForfeits(work.resolve("asymmetric.db"));
      verifyGuestDisconnectPreservesOwnerPendingReceipt(work.resolve("guest-disconnect.db"));
      verifyGuestLeavePreservesOwnerPendingReceipt(work.resolve("guest-leave.db"));
      verifyOwnerLeavePreservesGuestPendingReceipt(work.resolve("owner-leave.db"));
      verifyOwnerDisconnectPreservesGuestPendingReceipt(work.resolve("owner-disconnect.db"));
      verifyRouterPushesEndBattleToOnlineOpponent(work, work.resolve("router-push.db"));
      System.out.println("PASS: AutoBattleForfeitAndReceiptRegression (6/6 passed)");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void verifyAsymmetricLockDisconnectForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      check("LOCKED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner must be LOCKED");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest must remain READY");

      AutoBattleRooms.onDisconnect(dao, 202);

      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'")),
          "asymmetric lock disconnect must record forfeit battle log");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202"));
      check(ownerRating > 1000, "owner ELO must increase on asymmetric disconnect forfeit");
      check(guestRating < 1000, "guest ELO must decrease on asymmetric disconnect forfeit");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner seat must reset to WAITING after forfeit disconnect");
    }
  }

  private static void verifyGuestDisconnectPreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 202);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest disconnect must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "guest disconnect after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static void verifyGuestLeavePreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "leaving guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest leave must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='forfeit'")),
          "guest leave after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static void verifyOwnerLeavePreservesGuestPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      settleAsOwnerLeavingGuestPending(db, dao, owner, guest);

      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "owner leave must delete p14_auto_room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "owner leave must clear seats");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "owner leave must preserve guest p14_auto_pending_receipt");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='forfeit'")),
          "owner leave after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, receipt);

      Map<String, Object> secondReply = new HashMap<>();
      AutoBattleRooms.apply(dao, guest.characterId(), guest, new Packet(OP_AUTOBATTLE_END, EMPTY), secondReply);
      check(Boolean.TRUE.equals(secondReply.get("zenith.suppressUnresolvedReply")),
          "second OP_AUTOBATTLE_END after claiming receipt must be rejected");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
          "duplicate OP_AUTOBATTLE_END must not create another battle log");
    }
  }

  private static void verifyOwnerDisconnectPreservesGuestPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      settleAsOwnerLeavingGuestPending(db, dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 201);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "owner disconnect must delete p14_auto_room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "owner disconnect must clear seats");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "owner disconnect after settlement must not write FORFEIT_DISCONNECT log");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "owner disconnect must preserve guest p14_auto_pending_receipt");

      Map<String, Object> receipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, receipt);
    }
  }

  private static void verifyRouterPushesEndBattleToOnlineOpponent(Path work, Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      EmbeddedChannel ownerCh = new EmbeddedChannel();
      EmbeddedChannel guestCh = new EmbeddedChannel();
      Session owner = onlineActor(201, 2001L, "OwnerA", ownerCh);
      Session guest = onlineActor(202, 2002L, "GuestA", guestCh);
      try (GameContext ctx = openGameContext(work, db)) {
        ctx.sessions().add(owner);
        ctx.sessions().add(guest);
        preparePositionedBattle(dao, owner, guest);

        boolean handled = P12WaveRouter.tryHandle(ctx, owner, signed(OP_AUTOBATTLE_END, EMPTY));
        check(handled, "P12WaveRouter.tryHandle must handle owner OP_AUTOBATTLE_END");

        List<Packet> ownerFrames = drainPackets(ownerCh);
        List<Packet> guestFrames = drainPackets(guestCh);
        var route = P12BinaryWireCodec.route(OP_AUTOBATTLE_END);

        Packet ownerEnd = findPacket(ownerFrames, S2C_END_BATTLE);
        check(ownerEnd != null, "owner must receive 0x29F0 EndBattle reply");
        check(findPacket(ownerFrames, S2C_GOLD_SYNC) != null,
            "owner must receive gold sync packet (9317)");

        Packet guestEnd = findPacket(guestFrames, S2C_END_BATTLE);
        check(guestEnd != null, "online guest must immediately receive pushed 0x29F0 EndBattle");
        Map<String, Object> guestDecoded = P12BinaryWireCodec.decodeReply(route, guestEnd.body());
        check(((Number) guestDecoded.get("CurrentRound")).intValue() > 0,
            "pushed guest 0x29F0 must include CurrentRound > 0");
        check(Boolean.FALSE.equals(guestDecoded.get("IsRoomOwner")),
            "pushed guest 0x29F0 must set IsRoomOwner=false");
        check(findPacket(guestFrames, S2C_GOLD_SYNC) != null,
            "online guest must immediately receive gold sync packet (9317)");

        check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
            "pushing to online opponent must record only 1 battle log");
        check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
            "pushing to online opponent must consume guest p14_auto_pending_receipt");
        check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
            "guest seat must reset to WAITING after online push");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ownerCh.finishAndReleaseAll();
        guestCh.finishAndReleaseAll();
      }
    }
  }

  private static void preparePositionedBattle(P12WaveStateDao dao, Session owner, Session guest) {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
  }

  private static void settleAsOwnerLeavingGuestPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    preparePositionedBattle(dao, owner, guest);
    Map<String, Object> ownerEnd = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.TRUE.equals(ownerEnd.get("IsRoomOwner")), "owner settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "guest must enter SETTLED_PENDING after owner settles, got: " + pendingState);
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
        "guest must have p14_auto_pending_receipt row after owner settles");
  }

  private static void assertGuestReceiptClaimed(Database db, Map<String, Object> receipt) throws Exception {
    check(!Boolean.TRUE.equals(receipt.get("zenith.suppressUnresolvedReply")),
        "guest receipt claim must not be suppressed");
    check(((Number) receipt.get("CurrentRound")).intValue() > 0,
        "guest claimed receipt must include CurrentRound > 0");
    check(Boolean.FALSE.equals(receipt.get("IsRoomOwner")),
        "guest claimed receipt must set IsRoomOwner=false");
    check(Boolean.TRUE.equals(receipt.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "guest claimed receipt must set STOCK_GOLD_SYNC_KEY=true when reward gold > 0");
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
        "claiming guest pending receipt must keep battle log at 1 row");
    check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
        "claiming guest pending receipt must clear p14_auto_pending_receipt");
  }

  private static String settleAsGuestLeavingOwnerPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.FALSE.equals(guestEnd.get("IsRoomOwner")), "guest settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "owner must enter SETTLED_PENDING after guest settles, got: " + pendingState);
    return pendingState;
  }

  private static void assertOwnerReceiptClaimed(Database db, Map<String, Object> receipt) throws Exception {
    check(((Number) receipt.get("CurrentRound")).intValue() > 0, "claimed receipt must include CurrentRound");
    check(Boolean.TRUE.equals(receipt.get("IsRoomOwner")), "claimed receipt must set IsRoomOwner=true");
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
        "claiming pending receipt must not duplicate battle log");
    check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
        "owner seat must reset to WAITING after claiming receipt");
    check("ROOM_OPEN".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=201")),
        "owner session must project ROOM_OPEN after claiming receipt");
  }

  private static int createAndJoinReady(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Room")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    return roomId;
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Session onlineActor(
      int characterId, long accountId, String login, EmbeddedChannel channel) {
    Session session = new Session("online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("ctx.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
  }

  private static Database openDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),(202,2002,0,'HeroGuest',50)");
    }
    return db;
  }

  private static Path writeSyntheticCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, STAGE);
    Files.writeString(dir.resolve("AutoBattleInfo.xml"), xml);
    return root;
  }

  private static String scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
